"""Use case nộp một yêu cầu thẩm định qua API (thiết kế tuần 8, mục 12).

Luồng, mỗi bước DB là một transaction ngắn và không gọi LLM trong transaction nào:

1. Đã có bản ghi cùng chủ sở hữu và cùng `Idempotency-Key`: cùng `request_hash` thì trả lại bản đó (không
   thẩm định lại, kể cả khi job OCR đã bị dọn), khác hash thì `IdempotencyKeyReusedError`.
2. Phiên bản quy tắc phải có bảng quyền lợi; loại hóa đơn phải hợp nghiệp vụ của phiên bản.
3. Hóa đơn, findings, trạng thái HĐĐT, độ tin cậy và `data_class` lấy từ **job OCR của cùng chủ sở hữu**,
   không nhận từ client: client không tự khai được độ tin cậy hay nhãn `SYNTHETIC` (nhãn quyết định có
   được gửi Gemini không).
4. `AssessClaim` (tra điều khoản, LLM có trần thời gian, code tính tiền).
5. Chèn bản ghi. Request song song cùng khóa thắng trước thì trả bản của nó và bỏ bản vừa tính: thẩm định
   không đổi tiền nên gọi LLM hai lần chỉ tốn công, không sai.
"""

from collections.abc import Mapping
from dataclasses import dataclass, fields
from datetime import date, datetime
from decimal import Decimal
from typing import Any, Final, Protocol
from uuid import UUID

from insurbank_ai.application.claim.assess_claim import AssessClaim, AssessClaimCommand
from insurbank_ai.application.claim.record import CURRENCY, assessment_record
from insurbank_ai.application.ocr.codec import invoice_from_dict
from insurbank_ai.application.ports.claim_assessments import (
    ClaimAssessmentRepository,
    NewAssessment,
    StoredAssessment,
)
from insurbank_ai.application.ports.ocr_jobs import JobStatus, JobView, Owner
from insurbank_ai.domain.fraud import BehaviorFeatures, LineOfBusiness
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType
from insurbank_ai.domain.invoice.validation import Finding, FindingCode
from insurbank_ai.domain.invoice.verification import VerificationStatus
from insurbank_ai.domain.policy.benefits import schedule_for

INVOICE_TYPES: Final[Mapping[LineOfBusiness, frozenset[InvoiceType]]] = {
    LineOfBusiness.HEALTH: frozenset({InvoiceType.HOSPITAL}),
    LineOfBusiness.MOTOR: frozenset({InvoiceType.GARAGE, InvoiceType.REPAIR_SLIP_HANDWRITTEN}),
}


class OcrJobNotFoundError(LookupError):
    """Không có job OCR này cho chủ sở hữu hiện tại (không phân biệt với job của chủ khác)."""


class OcrJobNotReadyError(Exception):
    """Job OCR chưa xong: hỏi lại sau."""


class OcrJobFailedError(Exception):
    """Job OCR kết thúc FAILED: không có hóa đơn để thẩm định."""


class OcrResultPurgedError(Exception):
    """Kết quả OCR đã bị dọn sau hạn lưu: phải nộp lại ảnh."""


class InvoiceTypeMismatchError(ValueError):
    """Loại hóa đơn không thuộc nghiệp vụ của phiên bản quy tắc (VD hóa đơn viện phí cho sản phẩm xe)."""


class IdempotencyKeyReusedError(Exception):
    """`Idempotency-Key` đã dùng cho một request có nội dung khác."""


@dataclass(frozen=True)
class ClaimFacts:
    """Dữ kiện Java gửi kèm (hợp đồng, sự cố, lịch sử). Tên trường trùng `AssessClaimCommand`."""

    policy_effective_at: datetime | None
    policy_plate: str | None = None
    insured_vehicle: str | None = None
    inpatient_used: Decimal | None = None
    declared_incident_date: date | None = None
    photo_exif_date: date | None = None
    alcohol_mg_per_l: float | None = None
    driver_licence_valid: bool | None = None
    garage_is_partner: bool | None = None
    pre_repair_survey: bool | None = None
    duplicate_of_claim_id: str | None = None
    image_phash_similarity: float | None = None
    behavior: BehaviorFeatures | None = None


@dataclass(frozen=True)
class SubmitAssessment:
    owner: Owner
    idempotency_key: str
    request_hash: str
    claim_id: str
    product_version: str
    ocr_job_id: UUID
    facts: ClaimFacts


@dataclass(frozen=True)
class SubmitOutcome:
    stored: StoredAssessment
    replayed: bool
    """`True`: trả lại bản ghi đã có cho cùng khóa và cùng nội dung, không thẩm định lần này."""


class OcrJobReader(Protocol):
    """Phần của `OcrJobRepository` mà use case này cần."""

    async def get(self, job_id: UUID, owner: Owner) -> JobView | None: ...


class SubmitClaimAssessment:
    def __init__(
        self, ocr_jobs: OcrJobReader, assessments: ClaimAssessmentRepository, assess: AssessClaim
    ) -> None:
        self._ocr_jobs = ocr_jobs
        self._assessments = assessments
        self._assess = assess

    async def __call__(self, request: SubmitAssessment) -> SubmitOutcome:
        existing = await self._assessments.find_by_key(request.owner, request.idempotency_key)
        if existing is not None:
            return SubmitOutcome(_same_request(existing, request), replayed=True)

        schedule = schedule_for(request.product_version)
        job = await self._ocr_jobs.get(request.ocr_job_id, request.owner)
        command = _command(request, job)
        allowed = INVOICE_TYPES[schedule.line_of_business]
        if command.invoice.invoice_type not in allowed:
            raise InvoiceTypeMismatchError(
                f"Hóa đơn {command.invoice.invoice_type.value} không thuộc nghiệp vụ "
                f"{schedule.line_of_business.value} của {request.product_version}"
            )

        assessed = await self._assess.execute(command)
        assessment = assessed.assessment
        saved = await self._assessments.save(
            NewAssessment(
                owner=request.owner,
                idempotency_key=request.idempotency_key,
                request_hash=request.request_hash,
                claim_id=request.claim_id,
                ocr_job_id=request.ocr_job_id,
                product_version=request.product_version,
                decision=assessment.decision.value,
                claimed_amount=assessment.claimed_amount,
                covered_amount=assessment.covered_amount,
                approved_amount=assessment.approved_amount,
                currency=CURRENCY,
                fraud_score=None if assessment.fraud is None else assessment.fraud.score,
                audit_status=assessed.audit.status.value,
                model=assessed.audit.model,
                prompt_version=assessed.audit.prompt_version,
                result=assessment_record(assessed, command.invoice.buyer_citizen_id),
            )
        )
        if saved.created:
            return SubmitOutcome(saved.stored, replayed=False)
        return SubmitOutcome(_same_request(saved.stored, request), replayed=True)


def _same_request(stored: StoredAssessment, request: SubmitAssessment) -> StoredAssessment:
    if stored.request_hash != request.request_hash:
        raise IdempotencyKeyReusedError(request.idempotency_key)
    return stored


def _finished(job: JobView | None) -> tuple[JobView, Mapping[str, Any]]:
    """Job OCR đã SUCCEEDED và còn kết quả, kèm kết quả đó."""
    if job is None:
        raise OcrJobNotFoundError()
    if job.status in (JobStatus.PENDING, JobStatus.PROCESSING):
        raise OcrJobNotReadyError()
    if job.status is JobStatus.FAILED:
        raise OcrJobFailedError(job.failure_reason)
    if job.purged_at is not None or job.result is None:
        raise OcrResultPurgedError()
    return job, job.result


def _findings(raw: Any) -> tuple[Finding, ...]:
    # `message` không được lưu trong kết quả OCR; Fraud Score chỉ đọc mã, trường và hai giá trị.
    return tuple(
        Finding(FindingCode(f["code"]), f["field"], f.get("expected"), f.get("actual"), f["code"])
        for f in raw
    )


def _confidence(result: Mapping[str, Any], field: str) -> float | None:
    value = (result.get("field_confidence") or {}).get(field)
    return None if value is None else float(value)


def _command(request: SubmitAssessment, job: JobView | None) -> AssessClaimCommand:
    job, result = _finished(job)
    invoice: InvoiceExtraction = invoice_from_dict(result["extraction"])
    verification = result.get("verification")
    facts = {f.name: getattr(request.facts, f.name) for f in fields(ClaimFacts)}
    return AssessClaimCommand(
        claim_id=request.claim_id,
        product_version=request.product_version,
        invoice=invoice,
        ocr_findings=_findings(result.get("findings") or ()),
        verification_status=VerificationStatus(verification["status"]) if verification else None,
        total_amount_confidence=_confidence(result, "total_amount"),
        plate_confidence=_confidence(result, "plate_number"),
        data_class=job.data_class,
        **facts,
    )
