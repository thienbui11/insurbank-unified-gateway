"""Use case thẩm định: thứ tự bước, ngữ cảnh gửi LLM, LLM lỗi hoặc sai (thiết kế tuần 8, mục 8)."""

import asyncio
from collections.abc import Sequence
from dataclasses import replace
from datetime import UTC, date, datetime
from decimal import Decimal
from pathlib import Path
from typing import Any

import pytest

from insurbank_ai.application.claim.assess_claim import (
    AssessClaim,
    AssessClaimCommand,
    AuditStatus,
)
from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.claim_audit import (
    AuditContext,
    AuditResponse,
    AuditUnavailableError,
)
from insurbank_ai.application.ports.clauses import RetrievalMethod, RetrievedClause
from insurbank_ai.domain.claim.catalog import parse_price_catalog
from insurbank_ai.domain.claim.decision import Decision, GateCode
from insurbank_ai.domain.claim.proposal import AuditProposal, LineProposal
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType, LineItem, VatRate
from insurbank_ai.domain.policy.benefits import UnknownProductVersionError
from insurbank_ai.domain.policy.clause import Clause, parse_clauses

MOCK_DATA = Path(__file__).resolve().parents[5] / "mock-data"
CATALOG = parse_price_catalog((MOCK_DATA / "price_reference.csv").read_text(encoding="utf-8"))
CLAUSES = {
    c.clause_id: c
    for name in ("SK-2026.1.md", "XE-2026.1.md")
    for c in parse_clauses((MOCK_DATA / "policy-rules" / name).read_text(encoding="utf-8"))
}
EFFECTIVE = datetime(2026, 2, 1, tzinfo=UTC)

H2_LIKE = InvoiceExtraction(
    invoice_type=InvoiceType.HOSPITAL,
    buyer_name="Nguyễn Văn Bí Mật",
    buyer_citizen_id="079912345678",
    seller_tax_code="0312345678",
    plate_number="51K-999.99",
    service_start=date(2026, 11, 3),
    service_end=date(2026, 11, 3),
    diagnosis_or_damage="J02.9 Viêm họng cấp",
    line_items=(
        LineItem(
            description="Khám bệnh", item_code="MED-EXAM-OUT", amount=Decimal(1_100_000), vat_rate=VatRate.KCT
        ),
        LineItem(description="Thực phẩm chức năng", amount=Decimal(850_000), vat_rate=VatRate.KCT),
    ),
    total_amount=Decimal(1_950_000),
)


class FakeRetriever:
    def __init__(self, ranked: Sequence[str] = ()) -> None:
        self.ranked = list(ranked)
        self.queries: list[str] = []

    async def retrieve(self, product_version: str, query: str, limit: int = 5) -> list[RetrievedClause]:
        self.queries.append(query)
        found = [CLAUSES[c] for c in self.ranked if CLAUSES[c].product_version == product_version]
        return [RetrievedClause(c, 1.0, RetrievalMethod.FULL_TEXT) for c in found[:limit]]

    async def fetch(self, product_version: str, clause_ids: Sequence[str]) -> list[Clause]:
        return [CLAUSES[c] for c in clause_ids if CLAUSES[c].product_version == product_version]


class FakeAuditor:
    def __init__(
        self, proposal: AuditProposal | None = None, error: Exception | None = None, delay: float = 0
    ) -> None:
        self.proposal = proposal
        self.error = error
        self.delay = delay
        self.contexts: list[AuditContext] = []

    async def propose(self, context: AuditContext) -> AuditResponse:
        self.contexts.append(context)
        if self.delay:
            await asyncio.sleep(self.delay)
        if self.error is not None:
            raise self.error
        proposal = self.proposal or AuditProposal(tuple(LineProposal(line.index) for line in context.lines))
        return AuditResponse(proposal, model="fake-llm", prompt_version="v1")


def _command(invoice: InvoiceExtraction = H2_LIKE, **overrides: object) -> AssessClaimCommand:
    fields: dict[str, object] = {
        "claim_id": "CLM-TEST-1",
        "product_version": "SK-2026.1",
        "invoice": invoice,
        "ocr_findings": (),
        "verification_status": None,
        "total_amount_confidence": None,
        "data_class": DataClass.SYNTHETIC,
        "policy_effective_at": EFFECTIVE,
    }
    fields.update(overrides)
    return AssessClaimCommand(**fields)  # type: ignore[arg-type]


def _use_case(
    auditor: FakeAuditor, retriever: FakeRetriever | None = None, timeout: float = 5
) -> AssessClaim:
    return AssessClaim(retriever or FakeRetriever(), auditor, CATALOG, audit_timeout=timeout)


H2_PROPOSAL = AuditProposal((LineProposal(0), LineProposal(1, exclusion_clause_id="SK-5.1")))


async def test_accepted_proposal_drives_the_money_like_h2() -> None:
    result = await _use_case(FakeAuditor(H2_PROPOSAL)).execute(_command())

    assert result.assessment.decision is Decision.PARTIAL
    assert result.assessment.approved_amount == Decimal(880_000)
    assert result.audit.status is AuditStatus.ACCEPTED
    assert (result.audit.model, result.audit.prompt_version) == ("fake-llm", "v1")
    assert result.claim_id == "CLM-TEST-1"


async def test_context_shows_every_line_exclusion_plus_retrieved_clauses() -> None:
    auditor = FakeAuditor(H2_PROPOSAL)
    retriever = FakeRetriever(ranked=["SK-4.3", "SK-5.1", "XE-2.1"])

    result = await _use_case(auditor, retriever).execute(_command())

    [context] = auditor.contexts
    ids = [c.clause_id for c in context.clauses]
    assert ids[:3] == ["SK-5.1", "SK-5.2", "SK-5.3"]
    assert "SK-4.3" in ids and "XE-2.1" not in ids
    assert len(ids) == len(set(ids))
    assert context.exclusion_clause_ids == ("SK-5.1", "SK-5.2", "SK-5.3")
    assert {item.code for item in context.catalog} == set(CATALOG.prices_for(context.line_of_business))
    assert set(retriever.queries) == {"J02.9 Viêm họng cấp", "Khám bệnh", "Thực phẩm chức năng"}
    assert result.audit.context_clauses == tuple(ids)


async def test_context_never_carries_buyer_identity_plate_or_tax_code() -> None:
    auditor = FakeAuditor(H2_PROPOSAL)

    await _use_case(auditor).execute(_command())

    text = repr(auditor.contexts[0])
    for secret in ("Nguyễn Văn Bí Mật", "079912345678", "51K-999.99", "0312345678"):
        assert secret not in text


async def test_unreadable_invoice_never_reaches_the_llm() -> None:
    auditor = FakeAuditor()

    result = await _use_case(auditor).execute(_command(total_amount_confidence=0.62))

    assert auditor.contexts == []
    assert result.assessment.decision is Decision.MANUAL_REVIEW
    assert result.assessment.fraud is None
    assert result.audit.status is AuditStatus.SKIPPED


@pytest.mark.parametrize(
    ("auditor", "status"),
    [
        (FakeAuditor(error=AuditUnavailableError("Ollama không trả lời")), AuditStatus.UNAVAILABLE),
        (FakeAuditor(delay=1), AuditStatus.UNAVAILABLE),
        (
            FakeAuditor(AuditProposal((LineProposal(0), LineProposal(1, item_code="MED-FAKE")))),
            AuditStatus.REJECTED,
        ),
    ],
    ids=["error", "timeout", "rejected"],
)
async def test_unusable_llm_sends_the_claim_to_a_person(auditor: FakeAuditor, status: AuditStatus) -> None:
    result = await _use_case(auditor, timeout=0.05).execute(_command())

    assert result.audit.status is status
    assert result.audit.problem
    assert result.assessment.decision is Decision.MANUAL_REVIEW
    assert result.assessment.approved_amount is None
    assert GateCode.AUDIT_UNAVAILABLE in [r.code for r in result.assessment.reasons]


async def test_siu_still_wins_when_the_llm_is_down() -> None:
    command = _command(duplicate_of_claim_id="CLM-OLD", image_phash_similarity=0.97)

    result = await _use_case(FakeAuditor(error=AuditUnavailableError("x"))).execute(command)

    assert result.assessment.decision is Decision.SIU_REFERRAL
    assert result.assessment.approved_amount == 0


async def test_unavailable_audit_still_records_the_model_and_prompt_that_failed() -> None:
    error = AuditUnavailableError("Đầu ra không đọc được", model="ollama/m", prompt_version="claim_audit.v1")

    result = await _use_case(FakeAuditor(error=error)).execute(_command())

    assert result.audit.status is AuditStatus.UNAVAILABLE
    assert (result.audit.model, result.audit.prompt_version) == ("ollama/m", "claim_audit.v1")


async def test_near_limit_is_still_scored_when_the_llm_is_down() -> None:
    surgery = InvoiceExtraction(
        invoice_type=InvoiceType.HOSPITAL,
        service_start=date(2026, 11, 3),
        service_end=date(2026, 11, 5),
        line_items=(LineItem(description="Mổ", item_code="MED-DISC-SURG", amount=Decimal(48_000_000)),),
        total_amount=Decimal(48_000_000),
    )

    result = await _use_case(FakeAuditor(error=AuditUnavailableError("x"))).execute(_command(surgery))

    assert result.assessment.fraud is not None
    assert "NEAR_LIMIT" in [s.code for s in result.assessment.fraud.signals]


async def test_motor_alcohol_exclusion_rejects_the_claim() -> None:
    garage = InvoiceExtraction(
        invoice_type=InvoiceType.GARAGE,
        line_items=(LineItem(description="Đèn pha", item_code="AUTO-HEAD-VIOS", amount=Decimal(6_800_000)),),
        total_amount=Decimal(6_800_000),
    )

    result = await _use_case(FakeAuditor()).execute(
        _command(garage, product_version="XE-2026.1", alcohol_mg_per_l=0.3)
    )

    assert result.assessment.decision is Decision.REJECT
    assert result.assessment.cited_clauses == ("XE-5.1",)


async def test_unknown_product_version_is_refused_before_any_call() -> None:
    auditor = FakeAuditor()

    with pytest.raises(UnknownProductVersionError):
        await _use_case(auditor).execute(_command(product_version="SK-1999.1"))
    assert auditor.contexts == []


@pytest.mark.parametrize(
    ("override", "problem"),
    [
        ({"claim_id": " "}, "claim_id"),
        ({"policy_effective_at": datetime(2026, 2, 1)}, "múi giờ"),
        ({"inpatient_used": Decimal(-1)}, "inpatient_used"),
        ({"alcohol_mg_per_l": -0.1}, "alcohol"),
        ({"total_amount_confidence": 1.5}, "total_amount_confidence"),
    ],
)
def test_command_validates_itself(override: dict[str, Any], problem: str) -> None:
    with pytest.raises(ValueError, match=problem):
        replace(_command(), **override)


async def test_llm_code_quoted_in_another_unit_does_not_raise_price_inflation() -> None:
    """Đo tuần 8b (M2): LLM gán "Nhân công/giờ" cho nhân công trọn gói; so gói với giờ là sai."""
    labour = Decimal(2_263_636)
    garage = InvoiceExtraction(
        invoice_type=InvoiceType.GARAGE,
        line_items=(
            LineItem(
                description="Nhân công tháo lắp",
                unit="gói",
                quantity=Decimal(1),
                unit_price=labour,
                amount=labour,
            ),
        ),
        total_amount=labour,
    )
    auditor = FakeAuditor(AuditProposal((LineProposal(0, item_code="AUTO-LABOR-HR"),)))

    result = await _use_case(auditor).execute(_command(garage, product_version="XE-2026.1"))

    assert result.audit.status is AuditStatus.ACCEPTED
    assert result.assessment.fraud is not None
    assert "PRICE_INFLATION" not in [s.code for s in result.assessment.fraud.signals]


async def test_context_carries_the_insured_vehicle_from_the_policy() -> None:
    auditor = FakeAuditor(H2_PROPOSAL)

    await _use_case(auditor).execute(_command(insured_vehicle="Toyota Vios 2022"))

    assert auditor.contexts[0].insured_vehicle == "Toyota Vios 2022"
