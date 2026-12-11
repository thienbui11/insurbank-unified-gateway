"""Use case xử lý một job OCR: nhận job, đọc ảnh, kiểm tra cứng, tra cứu HĐĐT, tính độ tin cậy.

Một lần `run_once` xử lý tối đa một job và **không bao giờ ném lỗi** ra vòng worker: lỗi không
lường trước chỉ được ghi log (loại lỗi + id job, không ghi nội dung ảnh/hóa đơn) rồi trả job về
hàng đợi như khi model không trả lời (lỗi tạm thời như DB chập chờn có cơ hội qua khỏi); ở lần nhận
cuối thì job FAILED / `PROCESSING_ERROR`, không lẫn với `EXTRACTORS_UNAVAILABLE`. Bug tất định sẽ
thất bại cả 3 lần, cái giá chấp nhận được để không đánh rơi job vì lỗi thoáng qua.

Mọi lệnh ghi kết quả đều có điều kiện theo `lease_token`; trả `False` nghĩa là worker khác đã nhận
lại job, kết quả của ta bị bỏ và chỉ ghi một dòng WARNING.

`result` là cây JSON thuần (dict/list/str/int/bool/None) vì repository chỉ serialize nông.
Tiền trong `result` là chuỗi thập phân (thiết kế 5.8) để client không mất chính xác khi parse số.
"""

import logging
from collections.abc import Sequence
from datetime import timedelta
from decimal import Decimal
from typing import Final

from insurbank_ai.application.ocr.codec import invoice_to_dict
from insurbank_ai.application.ocr.confidence_table import ConfidenceTable, field_confidence
from insurbank_ai.application.ports.einvoice import EInvoiceVerificationPort
from insurbank_ai.application.ports.ocr_jobs import (
    MAX_ATTEMPTS,
    ClaimedJob,
    CompletedJob,
    ExtractorAudit,
    FailureReason,
    OcrJobRepository,
)
from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    VisionExtractorPort,
)
from insurbank_ai.domain.invoice.confidence import field_situations
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.validation import Finding, validate_detailed
from insurbank_ai.domain.invoice.verification import needs_review, verification_findings

logger = logging.getLogger(__name__)

UNPARSEABLE_REASON: Final = "EXTRACTION_UNPARSEABLE"
_MONEY_FIELDS: Final = ("subtotal", "vat_amount", "total_amount")
_LINE_MONEY_FIELDS: Final = ("unit_price", "amount")


class ProcessOcrJob:
    def __init__(
        self,
        repo: OcrJobRepository,
        extractor: VisionExtractorPort,
        verifier: EInvoiceVerificationPort,
        tables: Sequence[ConfidenceTable],
        lease: timedelta,
        backoff: Sequence[timedelta],
    ) -> None:
        if not backoff:
            raise ValueError("backoff không được rỗng")
        self._repo = repo
        self._extractor = extractor
        self._verifier = verifier
        self._tables = tuple(tables)
        self._lease = lease
        self._backoff = tuple(backoff)

    async def run_once(self) -> bool:
        """Xử lý một job; `False` nếu không có job nào để nhận."""
        try:
            job = await self._repo.claim(self._lease)
        except Exception as exc:  # DB lỗi: worker sẽ nghỉ rồi thử lại, không được chết
            logger.error("Không nhận được job (%s)", type(exc).__name__)
            return False
        if job is None:
            return False
        try:
            await self._process(job)
        except Exception as exc:  # vòng worker không được chết vì một job lỗi
            logger.error("Lỗi không lường trước khi xử lý job %s (%s)", job.id, type(exc).__name__)
            await self._release_after_error(job)
        return True

    async def _process(self, job: ClaimedJob) -> None:
        try:
            extracted = await self._extractor.extract(job.image, job.invoice_type)
        except ExtractionUnparseable as exc:
            # Model đã trả lời nhưng không đọc được: thử lại cũng vô ích, giữ nguyên văn và extractor
            # đã đọc để kiểm toán.
            written = await self._repo.fail(
                job, UNPARSEABLE_REASON, exc.raw_output, _audit_of_unparseable(exc)
            )
            self._note_lost(written, job)
            return
        except ExtractorUnavailable as unavailable:
            # Chỉ log mã lý do và lần nhận: `detail` có thể chứa thông điệp của thư viện HTTP.
            logger.warning(
                "Job %s: không extractor nào khả dụng (reason=%s, lần nhận %d)",
                job.id,
                unavailable.reason.value,
                job.attempts,
            )
            # Index theo số lần đã nhận; lần cuối (attempts == MAX) repository tự chuyển FAILED.
            retry_after = self._backoff[min(job.attempts - 1, len(self._backoff) - 1)]
            self._note_lost(await self._repo.release(job, retry_after), job)
            return
        bad_field = _invalid_amount_field(extracted.extraction)
        if bad_field is not None:
            # Số tiền không biểu diễn được theo hợp đồng (5.8): đọc lại cũng ra như cũ, không thử lại.
            logger.warning("Job %s có số tiền không hợp lệ ở trường %s", job.id, bad_field)
            written = await self._repo.fail(
                job, UNPARSEABLE_REASON, extracted.raw_output, _audit_of(extracted)
            )
            self._note_lost(written, job)
            return
        done = await self._build_completed(extracted)
        self._note_lost(await self._repo.complete(job, done), job)

    async def _build_completed(self, extracted: ExtractionResult) -> CompletedJob:
        extraction = extracted.extraction
        outcome = validate_detailed(extraction)
        verification = await self._verifier.verify(extraction)
        findings = (*outcome.findings, *verification_findings(verification))
        review_required, review_reasons = needs_review(findings)
        situations = field_situations(extraction, outcome, verification)
        confidence, table_id = field_confidence(self._tables, extracted, situations)
        result: dict[str, object] = {
            "extraction": _money_as_strings(invoice_to_dict(extraction), extraction),
            "findings": [_finding_to_dict(f) for f in findings],
            "verification": {
                "status": verification.status.value,
                "mismatched_fields": [m.field for m in verification.mismatches],
            },
            "field_confidence": dict(confidence),
            "confidence_table": table_id,
            "review_required": review_required,
            "review_reasons": list(review_reasons),
        }
        return CompletedJob(
            result=result,
            raw_output=extracted.raw_output,
            extractor_id=extracted.extractor_id,
            model=extracted.model_version,
            model_digest=extracted.model_digest,
            prompt_version=extracted.prompt_version,
            fallback_reason=extracted.fallback_reason,
        )

    async def _release_after_error(self, job: ClaimedJob) -> None:
        """Thử lại sau backoff; lần nhận cuối thì FAILED / `PROCESSING_ERROR` (không qua `release`,
        vì `release` ghi `EXTRACTORS_UNAVAILABLE`)."""
        try:
            if job.attempts >= MAX_ATTEMPTS:
                written = await self._repo.fail(job, FailureReason.PROCESSING_ERROR.value)
            else:
                retry_after = self._backoff[min(job.attempts - 1, len(self._backoff) - 1)]
                written = await self._repo.release(job, retry_after)
            self._note_lost(written, job)
        except Exception as exc:  # DB hỏng: job được nhận lại (hoặc expire_exhausted) khi hết hạn giữ
            logger.error("Không trả được job %s về hàng đợi (%s)", job.id, type(exc).__name__)

    @staticmethod
    def _note_lost(written: bool, job: ClaimedJob) -> None:
        if not written:
            logger.warning("Job %s đã mất hạn giữ, bỏ kết quả của lần xử lý này", job.id)


def _audit_of(extracted: ExtractionResult) -> ExtractorAudit:
    return ExtractorAudit(
        extractor_id=extracted.extractor_id,
        model=extracted.model_version,
        model_digest=extracted.model_digest,
        prompt_version=extracted.prompt_version,
        fallback_reason=extracted.fallback_reason,
    )


def _audit_of_unparseable(error: ExtractionUnparseable) -> ExtractorAudit | None:
    """`None` khi lỗi không mang extractor (VD extractor giả): job FAILED với `extractor: null`."""
    if error.extractor_id is None:
        return None
    return ExtractorAudit(
        extractor_id=error.extractor_id,
        model=error.model_version,
        model_digest=error.model_digest,
        prompt_version=error.prompt_version,
        fallback_reason=error.fallback_reason,
    )


def _finding_to_dict(finding: Finding) -> dict[str, object]:
    return {
        "code": finding.code.value,
        "field": finding.field,
        "expected": finding.expected,
        "actual": finding.actual,
    }


_MAX_INTEGER_DIGITS: Final = 17
_CENT: Final = Decimal("0.01")


def _invalid_amount_field(extraction: InvoiceExtraction) -> str | None:
    """Tên trường tiền đầu tiên không hợp lệ (không hữu hạn, âm, quá 2 số lẻ, quá 17 chữ số nguyên)."""
    for name in _MONEY_FIELDS:
        if not _is_valid_money(getattr(extraction, name)):
            return name
    for line in extraction.line_items:
        if line.quantity is not None and not line.quantity.is_finite():
            return "line_items.quantity"
        for name in _LINE_MONEY_FIELDS:
            if not _is_valid_money(getattr(line, name)):
                return f"line_items.{name}"
    return None


def _is_valid_money(value: Decimal | None) -> bool:
    if value is None:
        return True
    if not value.is_finite() or value < 0 or value >= 10**_MAX_INTEGER_DIGITS:
        return False
    return value == value.quantize(_CENT)


def _format_money(value: Decimal) -> str:
    """Chuỗi khớp `^\\d{1,17}(\\.\\d{1,2})?$`; giá trị đã được `_is_valid_money` kiểm trước."""
    if value == value.to_integral_value():
        return str(int(value))
    return format(value.normalize(), "f")


def _money_as_strings(data: dict[str, object], extraction: InvoiceExtraction) -> dict[str, object]:
    """Đổi các trường tiền sang chuỗi thập phân; `invoice_to_dict` giữ nguyên (golden không đổi byte)."""
    out = dict(data)
    for name in _MONEY_FIELDS:
        value = getattr(extraction, name)
        if value is not None:
            out[name] = _format_money(value)
    lines = out.get("line_items")
    if isinstance(lines, list):
        for rendered, line in zip(lines, extraction.line_items, strict=True):
            for name in _LINE_MONEY_FIELDS:
                value = getattr(line, name)
                if value is not None:
                    rendered[name] = _format_money(value)
    return out
