"""Use case xử lý một job OCR: nhận job, đọc ảnh, kiểm tra cứng, tra cứu HĐĐT, tính độ tin cậy.

Một lần `run_once` xử lý tối đa một job và **không bao giờ ném lỗi** ra vòng worker: lỗi không
lường trước chỉ được ghi log (loại lỗi + id job, không ghi nội dung ảnh/hóa đơn) rồi trả job về
hàng đợi. Mọi lệnh ghi kết quả đều có điều kiện theo `lease_token`; trả `False` nghĩa là worker
khác đã nhận lại job, kết quả của ta bị bỏ và chỉ ghi một dòng WARNING.

`result` là cây JSON thuần (dict/list/str/int/bool/None) vì repository chỉ serialize nông.
Tiền trong `result` là chuỗi thập phân (thiết kế 5.8) để client không mất chính xác khi parse số.
"""

import logging
from collections.abc import Sequence
from datetime import timedelta
from typing import Final

from insurbank_ai.application.ocr.codec import invoice_to_dict
from insurbank_ai.application.ocr.confidence_table import ConfidenceTable, field_confidence
from insurbank_ai.application.ports.einvoice import EInvoiceVerificationPort
from insurbank_ai.application.ports.ocr_jobs import ClaimedJob, CompletedJob, OcrJobRepository
from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    VisionExtractorPort,
)
from insurbank_ai.domain.invoice.confidence import field_situations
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
        job = await self._repo.claim(self._lease)
        if job is None:
            return False
        try:
            await self._process(job)
        except Exception as exc:  # vòng worker không được chết vì một job lỗi
            logger.error("Lỗi không lường trước khi xử lý job %s (%s)", job.id, type(exc).__name__)
            await self._release_safely(job)
        return True

    async def _process(self, job: ClaimedJob) -> None:
        try:
            extracted = await self._extractor.extract(job.image, job.invoice_type)
        except ExtractionUnparseable as exc:
            # Model đã trả lời nhưng không đọc được: thử lại cũng vô ích, giữ nguyên văn để kiểm toán.
            self._note_lost(await self._repo.fail(job, UNPARSEABLE_REASON, exc.raw_output), job)
            return
        except ExtractorUnavailable:
            # Index theo số lần đã nhận; lần cuối (attempts == MAX) repository tự chuyển FAILED.
            retry_after = self._backoff[min(job.attempts - 1, len(self._backoff) - 1)]
            self._note_lost(await self._repo.release(job, retry_after), job)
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
            "extraction": _money_as_strings(invoice_to_dict(extraction)),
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

    async def _release_safely(self, job: ClaimedJob) -> None:
        retry_after = self._backoff[min(job.attempts - 1, len(self._backoff) - 1)]
        try:
            self._note_lost(await self._repo.release(job, retry_after), job)
        except Exception as exc:  # DB hỏng: job sẽ được nhận lại khi hết hạn giữ
            logger.error("Không trả được job %s về hàng đợi (%s)", job.id, type(exc).__name__)

    @staticmethod
    def _note_lost(written: bool, job: ClaimedJob) -> None:
        if not written:
            logger.warning("Job %s đã mất hạn giữ, bỏ kết quả của lần xử lý này", job.id)


def _finding_to_dict(finding: Finding) -> dict[str, object]:
    return {
        "code": finding.code.value,
        "field": finding.field,
        "expected": finding.expected,
        "actual": finding.actual,
    }


def _money_as_strings(data: dict[str, object]) -> dict[str, object]:
    """Đổi các trường tiền sang chuỗi thập phân; `invoice_to_dict` giữ nguyên (golden không đổi byte)."""
    out = dict(data)
    for name in _MONEY_FIELDS:
        if out.get(name) is not None:
            out[name] = str(out[name])
    lines = out.get("line_items")
    if isinstance(lines, list):
        out["line_items"] = [
            {k: (str(v) if k in _LINE_MONEY_FIELDS and v is not None else v) for k, v in line.items()}
            for line in lines
        ]
    return out
