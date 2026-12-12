"""Cho từng tài liệu đi qua extractor rồi qua bộ kiểm tra cứng.

Chạy tuần tự: free tier của Gemini giới hạn số request mỗi phút, còn fake thì đủ nhanh. Extractor
ném lỗi ở tài liệu nào thì tài liệu đó thành kết quả lỗi (mọi trường tính sai), bộ chấm không dừng.
"""

import asyncio
from dataclasses import dataclass
from typing import Final

from evals.ocr.dataset import EvalDataset, EvalDocument
from insurbank_ai.application.ports.einvoice import EInvoiceVerificationPort
from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
    VisionExtractorPort,
)
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.validation import Finding, validate
from insurbank_ai.domain.invoice.verification import verification_findings

RATE_LIMIT_WAIT_SECONDS: Final = 30
"""Chờ 30 giây nhân số lần thử khi gặp 429: free tier tính theo phút, nên chờ lâu dần là đủ."""


@dataclass(frozen=True)
class DocumentOutcome:
    document: EvalDocument
    extraction: InvoiceExtraction | None
    findings: tuple[Finding, ...] = ()
    error: str | None = None
    raw_output: str | None = None
    """Nguyên văn model trả về, kể cả khi không parse được: để xem model đọc sai thế nào."""


@dataclass(frozen=True)
class RunResult:
    extractor_id: str
    model_version: str | None
    prompt_version: str | None
    model_digest: str | None
    outcomes: tuple[DocumentOutcome, ...]


async def _extract_with_retry(
    extractor: VisionExtractorPort, doc: EvalDocument, rate_limit_retries: int
) -> ExtractionResult:
    """Chỉ chờ rồi thử lại khi bị giới hạn tốc độ; mọi lỗi khác ném ra ngay.

    Bộ chấm không đi qua chuỗi dự phòng (thiết kế mục 5.2): mục tiêu là đo đúng một model, nên gặp 429
    thì chờ chứ không chuyển sang model khác.
    """
    attempt = 0
    while True:
        try:
            return await extractor.extract(doc.input_path.read_bytes(), doc.truth.invoice_type)
        except ExtractorUnavailable as exc:
            if exc.reason is not UnavailableReason.RATE_LIMITED or attempt >= rate_limit_retries:
                raise
            attempt += 1
            await asyncio.sleep(RATE_LIMIT_WAIT_SECONDS * attempt)


async def run(
    dataset: EvalDataset,
    extractor: VisionExtractorPort,
    extractor_id: str,
    *,
    rate_limit_retries: int = 0,
    verifier: EInvoiceVerificationPort | None = None,
) -> RunResult:
    """`verifier=None` giữ hành vi cũ: chỉ có mã của bộ kiểm tra cứng, không có bước tra cứu HĐĐT."""
    outcomes = []
    model_version = prompt_version = model_digest = None
    for doc in dataset.documents:
        try:
            result = await _extract_with_retry(extractor, doc, rate_limit_retries)
        except Exception as exc:
            raw = exc.raw_output if isinstance(exc, ExtractionUnparseable) else None
            outcomes.append(DocumentOutcome(doc, None, error=f"{type(exc).__name__}: {exc}", raw_output=raw))
            continue
        model_version = model_version or result.model_version
        prompt_version = prompt_version or result.prompt_version
        model_digest = model_digest or result.model_digest
        findings = validate(result.extraction)
        if verifier is not None:
            findings = (*findings, *verification_findings(await verifier.verify(result.extraction)))
        outcomes.append(DocumentOutcome(doc, result.extraction, findings, raw_output=result.raw_output))
    return RunResult(extractor_id, model_version, prompt_version, model_digest, tuple(outcomes))


def run_sync(
    dataset: EvalDataset,
    extractor: VisionExtractorPort,
    extractor_id: str,
    *,
    rate_limit_retries: int = 0,
    verifier: EInvoiceVerificationPort | None = None,
) -> RunResult:
    return asyncio.run(
        run(dataset, extractor, extractor_id, rate_limit_retries=rate_limit_retries, verifier=verifier)
    )
