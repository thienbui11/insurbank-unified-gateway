"""Cho từng tài liệu đi qua extractor rồi qua bộ kiểm tra cứng.

Chạy tuần tự: free tier của Gemini giới hạn số request mỗi phút, còn fake thì đủ nhanh. Extractor
ném lỗi ở tài liệu nào thì tài liệu đó thành kết quả lỗi (mọi trường tính sai), bộ chấm không dừng.
"""

import asyncio
from dataclasses import dataclass

from evals.ocr.dataset import EvalDataset, EvalDocument
from insurbank_ai.application.ports.vision import VisionExtractorPort
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.validation import Finding, validate


@dataclass(frozen=True)
class DocumentOutcome:
    document: EvalDocument
    extraction: InvoiceExtraction | None
    findings: tuple[Finding, ...] = ()
    error: str | None = None


@dataclass(frozen=True)
class RunResult:
    extractor_id: str
    model_version: str | None
    prompt_version: str | None
    outcomes: tuple[DocumentOutcome, ...]


async def run(dataset: EvalDataset, extractor: VisionExtractorPort, extractor_id: str) -> RunResult:
    outcomes = []
    model_version = prompt_version = None
    for doc in dataset.documents:
        try:
            result = await extractor.extract(doc.input_path.read_bytes(), doc.truth.invoice_type)
        except Exception as exc:
            outcomes.append(DocumentOutcome(doc, None, error=f"{type(exc).__name__}: {exc}"))
            continue
        model_version = model_version or result.model_version
        prompt_version = prompt_version or result.prompt_version
        outcomes.append(DocumentOutcome(doc, result.extraction, validate(result.extraction)))
    return RunResult(extractor_id, model_version, prompt_version, tuple(outcomes))


def run_sync(dataset: EvalDataset, extractor: VisionExtractorPort, extractor_id: str) -> RunResult:
    return asyncio.run(run(dataset, extractor, extractor_id))
