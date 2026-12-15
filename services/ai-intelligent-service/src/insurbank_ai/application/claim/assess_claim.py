"""Use case thẩm định một yêu cầu bồi thường (thiết kế tuần 8, mục 8).

Luồng: cổng OCR → tra điều khoản → LLM đề xuất phân loại dòng (có hạn thời gian) → hậu kiểm đề xuất →
tính tiền → Fraud Score → quyết định. LLM chỉ ảnh hưởng tới (1) dòng nào bị loại trừ, (2) mã danh mục
của dòng không in mã, (3) tối đa 10 điểm tường thuật; mọi thứ còn lại là code.

Không ghi DB, không gọi HTTP: lưu kết quả và API là việc của tuần 8b. Lỗi tra điều khoản (DB) không bị
nuốt: không có ngữ cảnh thì không thẩm định.
"""

import asyncio
from dataclasses import dataclass, replace
from datetime import date, datetime
from decimal import Decimal
from enum import StrEnum

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.claim_audit import (
    AuditContext,
    AuditLine,
    AuditUnavailableError,
    ClaimAuditPort,
)
from insurbank_ai.application.ports.clauses import ClauseRetrieverPort
from insurbank_ai.domain.claim.catalog import PriceCatalog
from insurbank_ai.domain.claim.coverage import CapUsage, compute_coverage
from insurbank_ai.domain.claim.decision import ClaimAssessment, decide, ocr_gate, whole_claim_exclusion
from insurbank_ai.domain.claim.proposal import AcceptedProposal, ProposalRejectedError, accept_proposal
from insurbank_ai.domain.fraud import BehaviorFeatures, FraudEvidence, assess_fraud
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.validation import Finding
from insurbank_ai.domain.invoice.verification import VerificationStatus
from insurbank_ai.domain.policy.benefits import Schedule, schedule_for
from insurbank_ai.domain.policy.clause import Clause

DEFAULT_AUDIT_TIMEOUT_SECONDS = 90.0
RETRIEVED_PER_QUERY = 3
RETRIEVED_MAX = 8


@dataclass(frozen=True)
class AssessClaimCommand:
    claim_id: str
    product_version: str
    invoice: InvoiceExtraction
    ocr_findings: tuple[Finding, ...]
    verification_status: VerificationStatus | None
    total_amount_confidence: float | None
    data_class: DataClass
    policy_effective_at: datetime | None
    policy_plate: str | None = None
    plate_confidence: float | None = None
    inpatient_used: Decimal | None = None
    """Hạn mức nội trú đã dùng trong năm hợp đồng (Java gửi). `None` = chưa dùng."""
    declared_incident_date: date | None = None
    photo_exif_date: date | None = None
    alcohol_mg_per_l: float | None = None
    driver_licence_valid: bool | None = None
    garage_is_partner: bool | None = None
    pre_repair_survey: bool | None = None
    duplicate_of_claim_id: str | None = None
    image_phash_similarity: float | None = None
    behavior: BehaviorFeatures | None = None
    insured_vehicle: str | None = None
    """Hãng, dòng, đời xe trên hợp đồng (VD `Toyota Vios 2022`), do Java gửi. Không phải PII (khác biển
    số); LLM cần nó để gán mã phụ tùng cho phiếu viết tay chỉ ghi "Đèn pha"."""

    def __post_init__(self) -> None:
        if not self.claim_id.strip():
            raise ValueError("claim_id rỗng")
        if self.policy_effective_at is not None and self.policy_effective_at.tzinfo is None:
            raise ValueError("policy_effective_at phải có múi giờ")
        if self.inpatient_used is not None and self.inpatient_used < 0:
            raise ValueError("inpatient_used âm")
        if self.alcohol_mg_per_l is not None and self.alcohol_mg_per_l < 0:
            raise ValueError("alcohol_mg_per_l âm")
        for name in ("total_amount_confidence", "plate_confidence", "image_phash_similarity"):
            value = getattr(self, name)
            if value is not None and not 0 <= value <= 1:
                raise ValueError(f"{name} phải trong [0, 1]")


class AuditStatus(StrEnum):
    ACCEPTED = "ACCEPTED"
    REJECTED = "REJECTED"
    """LLM trả lời nhưng đề xuất sai danh sách đóng."""
    UNAVAILABLE = "UNAVAILABLE"
    """LLM lỗi hoặc hết thời gian."""
    SKIPPED = "SKIPPED"
    """Không gọi LLM (ảnh không đọc chắc được tiền)."""


@dataclass(frozen=True)
class AuditTrail:
    status: AuditStatus
    product_version: str
    context_clauses: tuple[str, ...] = ()
    model: str | None = None
    prompt_version: str | None = None
    problem: str | None = None
    narrative_reason: str | None = None


@dataclass(frozen=True)
class AssessClaimResult:
    claim_id: str
    assessment: ClaimAssessment
    audit: AuditTrail


class AssessClaim:
    def __init__(
        self,
        retriever: ClauseRetrieverPort,
        auditor: ClaimAuditPort,
        catalog: PriceCatalog,
        *,
        audit_timeout: float = DEFAULT_AUDIT_TIMEOUT_SECONDS,
    ) -> None:
        self._retriever = retriever
        self._auditor = auditor
        self._catalog = catalog
        self._audit_timeout = audit_timeout

    async def execute(self, command: AssessClaimCommand) -> AssessClaimResult:
        schedule = schedule_for(command.product_version)
        invoice = command.invoice
        ocr_problem = ocr_gate(invoice, command.total_amount_confidence)
        if ocr_problem is not None:
            assessment = decide(
                schedule,
                None,
                ocr_problem=ocr_problem,
                fraud=None,
                exclusion=None,
                audit_problem=None,
                coverage=None,
            )
            trail = AuditTrail(AuditStatus.SKIPPED, command.product_version, problem=ocr_problem)
            return AssessClaimResult(command.claim_id, assessment, trail)

        clauses = await self._context_clauses(command, schedule)
        context = self._context(command, schedule, clauses)
        accepted, trail = await self._audit(context, invoice)

        coverage = compute_coverage(
            invoice,
            schedule,
            exclusions=accepted.exclusions if accepted else None,
            classified_item_codes=accepted.classified_item_codes if accepted else None,
            inpatient_used=command.inpatient_used,
        )
        fraud = assess_fraud(self._evidence(command, schedule, coverage.usages, accepted))
        exclusion = whole_claim_exclusion(
            schedule,
            alcohol_mg_per_l=command.alcohol_mg_per_l,
            driver_licence_valid=command.driver_licence_valid,
        )
        assessment = decide(
            schedule,
            invoice.total_amount,
            ocr_problem=None,
            fraud=fraud,
            exclusion=exclusion,
            audit_problem=trail.problem if accepted is None else None,
            # LLM lỗi thì vẫn tính `coverage` (không loại trừ dòng nào) để có mức dùng trần cho NEAR_LIMIT,
            # nhưng không đưa vào quyết định: chưa biết dòng nào bị loại trừ thì không có số tiền.
            coverage=coverage if accepted else None,
        )
        return AssessClaimResult(command.claim_id, assessment, trail)

    async def _context_clauses(self, command: AssessClaimCommand, schedule: Schedule) -> tuple[Clause, ...]:
        """Mọi điều khoản loại trừ theo dòng (danh sách đóng phải hiện đủ) + kết quả tra cứu cho từng câu."""
        version = command.product_version
        chosen: dict[str, Clause] = {
            c.clause_id: c for c in await self._retriever.fetch(version, schedule.line_exclusions)
        }
        invoice = command.invoice
        queries = [invoice.diagnosis_or_damage, *(line.description for line in invoice.line_items)]
        retrieved: dict[str, Clause] = {}
        for query in dict.fromkeys(q.strip() for q in queries if q and q.strip()):
            for found in await self._retriever.retrieve(version, query, limit=RETRIEVED_PER_QUERY):
                if found.clause.clause_id not in chosen:
                    retrieved.setdefault(found.clause.clause_id, found.clause)
        chosen.update(list(retrieved.items())[:RETRIEVED_MAX])
        return tuple(chosen.values())

    def _context(
        self, command: AssessClaimCommand, schedule: Schedule, clauses: tuple[Clause, ...]
    ) -> AuditContext:
        invoice = command.invoice
        return AuditContext(
            product_version=command.product_version,
            line_of_business=schedule.line_of_business,
            diagnosis_or_damage=invoice.diagnosis_or_damage,
            free_text_notes=invoice.free_text_notes,
            lines=tuple(
                AuditLine(i, li.description, li.item_code, li.unit, li.quantity, li.unit_price, li.amount)
                for i, li in enumerate(invoice.line_items)
            ),
            clauses=clauses,
            catalog=self._catalog.items_for(schedule.line_of_business),
            exclusion_clause_ids=schedule.line_exclusions,
            data_class=command.data_class,
            insured_vehicle=command.insured_vehicle,
        )

    async def _audit(
        self, context: AuditContext, invoice: InvoiceExtraction
    ) -> tuple[AcceptedProposal | None, AuditTrail]:
        base = AuditTrail(
            AuditStatus.UNAVAILABLE,
            context.product_version,
            context_clauses=tuple(c.clause_id for c in context.clauses),
        )
        try:
            async with asyncio.timeout(self._audit_timeout):
                response = await self._auditor.propose(context)
        except TimeoutError:
            return None, replace(base, problem=f"LLM không trả lời trong {self._audit_timeout:g} giây")
        except AuditUnavailableError as exc:
            return None, replace(
                base,
                problem=f"LLM không dùng được: {exc}",
                model=exc.model,
                prompt_version=exc.prompt_version,
            )

        audited = replace(base, model=response.model, prompt_version=response.prompt_version)
        try:
            accepted = accept_proposal(
                response.proposal,
                invoice.line_items,
                {item.code for item in context.catalog},
                context.exclusion_clause_ids,
            )
        except ProposalRejectedError as exc:
            return None, replace(audited, status=AuditStatus.REJECTED, problem=str(exc))
        return accepted, replace(
            audited, status=AuditStatus.ACCEPTED, narrative_reason=accepted.narrative_reason or None
        )

    def _evidence(
        self,
        command: AssessClaimCommand,
        schedule: Schedule,
        usages: tuple[CapUsage, ...],
        accepted: AcceptedProposal | None,
    ) -> FraudEvidence:
        return FraudEvidence(
            line_of_business=schedule.line_of_business,
            invoice=command.invoice,
            ocr_findings=command.ocr_findings,
            verification_status=command.verification_status,
            duplicate_of_claim_id=command.duplicate_of_claim_id,
            policy_plate=command.policy_plate,
            plate_confidence=command.plate_confidence,
            policy_effective_at=command.policy_effective_at,
            declared_incident_date=command.declared_incident_date,
            photo_exif_date=command.photo_exif_date,
            image_phash_similarity=command.image_phash_similarity,
            behavior=command.behavior,
            benefit_usage=tuple(u.usage for u in usages),
            garage_is_partner=command.garage_is_partner,
            pre_repair_survey=command.pre_repair_survey,
            price_reference=self._catalog.prices_for(schedule.line_of_business),
            reference_units=self._catalog.units_for(schedule.line_of_business),
            classified_item_codes=accepted.classified_item_codes if accepted else None,
            llm_points=accepted.narrative_points if accepted else None,
        )
