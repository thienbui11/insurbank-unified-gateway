"""Cho từng tài liệu đi qua extractor rồi qua bộ kiểm tra cứng.

Chạy tuần tự: free tier của Gemini giới hạn số request mỗi phút, còn fake thì đủ nhanh. Extractor
ném lỗi ở tài liệu nào thì tài liệu đó thành kết quả lỗi (mọi trường tính sai), bộ chấm không dừng.

Checkpoint: đo 300 hóa đơn trên GPU Colab mất vài giờ và phiên có thể bị ngắt bất cứ lúc nào, nên mỗi
tài liệu được ghi ngay một dòng (cùng định dạng `extractions.jsonl`) vào file checkpoint, và lần chạy
`resume=True` bỏ qua các tài liệu đã có. Phát hiện của bộ kiểm tra không lưu mà tính lại từ bản đọc đã
lưu: code thuần, cùng đầu vào thì cùng kết quả.
"""

import asyncio
import json
import os
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Final

from evals.ocr.dataset import EvalDataset, EvalDocument
from insurbank_ai.application.ocr.codec import invoice_from_dict, invoice_to_dict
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

MAX_CONSECUTIVE_UNAVAILABLE: Final = 3
"""Có checkpoint mà extractor không trả lời liền 3 tài liệu thì dừng thay vì ghi lỗi cho mọi tài liệu
còn lại: đó là hạ tầng hỏng (Ollama chết, hết quota Gemini trong ngày), không phải chất lượng model.
Các tài liệu đó không vào checkpoint nên lần `resume` đọc lại chúng. Một lần lẻ thì vẫn tính là lỗi."""

_MODEL_FIELDS: Final = ("model", "model_digest", "prompt_version")


class CheckpointError(ValueError):
    """Checkpoint không dùng tiếp được: của model/prompt khác, của bộ dữ liệu khác, hoặc hỏng giữa file."""


class RunInterruptedError(RuntimeError):
    """Dừng vì extractor không trả lời nhiều lần liền; chạy lại với `resume=True` để đọc tiếp."""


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
    checkpoint: Path | None = None,
    resume: bool = False,
) -> RunResult:
    """`verifier=None` giữ hành vi cũ: chỉ có mã của bộ kiểm tra cứng, không có bước tra cứu HĐĐT.

    `checkpoint`: file ghi dần từng tài liệu. File đã tồn tại mà không `resume` thì từ chối (không trộn
    hai lần chạy). `resume=True`: tài liệu có trong checkpoint không gọi model nữa; checkpoint của model,
    digest hay prompt khác với lần chạy này thì từ chối.
    """
    done = _open_checkpoint(checkpoint, resume, dataset)
    carried: dict[str, str | None] = {field: None for field in _MODEL_FIELDS}
    for row in done.values():
        _carry(carried, {field: row.get(field) for field in _MODEL_FIELDS})
    outcomes: list[DocumentOutcome] = []
    unavailable: list[dict[str, Any]] = []
    for doc in dataset.documents:
        stored = done.get(doc.doc_id)
        if stored is not None:
            outcomes.append(await _restore(doc, stored, verifier))
            continue
        try:
            result = await _extract_with_retry(extractor, doc, rate_limit_retries)
        except Exception as exc:
            raw = exc.raw_output if isinstance(exc, ExtractionUnparseable) else None
            outcome = DocumentOutcome(doc, None, error=f"{type(exc).__name__}: {exc}", raw_output=raw)
            outcomes.append(outcome)
            # Model đã trả lời nhưng không parse được: vẫn biết model, prompt nào đọc (adapter gắn sẵn).
            failed_by = _unparseable_model_fields(exc)
            _carry(carried, failed_by)
            if checkpoint is None:
                continue
            row = _row(outcome, failed_by)
            if isinstance(exc, ExtractorUnavailable):
                unavailable.append(row)
                if len(unavailable) >= MAX_CONSECUTIVE_UNAVAILABLE:
                    raise RunInterruptedError(
                        f"Extractor không trả lời {len(unavailable)} tài liệu liền (lần cuối: {doc.doc_id}); "
                        "chạy lại với resume để đọc tiếp"
                    ) from exc
                continue
            _append(checkpoint, *unavailable, row)
            unavailable.clear()
            continue
        recorded = {
            "model": result.model_version,
            "model_digest": result.model_digest,
            "prompt_version": result.prompt_version,
        }
        _carry(carried, recorded)
        findings = await _findings(result.extraction, verifier)
        outcome = DocumentOutcome(doc, result.extraction, findings, raw_output=result.raw_output)
        outcomes.append(outcome)
        if checkpoint is not None:
            _append(checkpoint, *unavailable, _row(outcome, recorded))
            unavailable.clear()
    if checkpoint is not None:
        _append(checkpoint, *unavailable)
    return RunResult(
        extractor_id, carried["model"], carried["prompt_version"], carried["model_digest"], tuple(outcomes)
    )


async def _findings(
    extraction: InvoiceExtraction, verifier: EInvoiceVerificationPort | None
) -> tuple[Finding, ...]:
    findings = validate(extraction)
    if verifier is not None:
        findings = (*findings, *verification_findings(await verifier.verify(extraction)))
    return findings


def _unparseable_model_fields(exc: Exception) -> dict[str, str | None]:
    if not isinstance(exc, ExtractionUnparseable):
        return dict.fromkeys(_MODEL_FIELDS)
    return {
        "model": exc.model_version,
        "model_digest": exc.model_digest,
        "prompt_version": exc.prompt_version,
    }


def _carry(carried: dict[str, str | None], seen: Mapping[str, str | None]) -> None:
    """Giữ giá trị đầu tiên của mỗi trường model; gặp giá trị khác thì lần chạy đang trộn hai model/prompt."""
    for field in _MODEL_FIELDS:
        value = seen.get(field)
        if value is None:
            continue
        if carried[field] is None:
            carried[field] = value
        elif carried[field] != value:
            raise CheckpointError(
                f"Checkpoint có {field}={carried[field]!r}, lần chạy này {value!r}: không trộn"
            )


def _row(outcome: DocumentOutcome, model_fields: Mapping[str, str | None]) -> dict[str, Any]:
    return {
        "doc_id": outcome.document.doc_id,
        "extraction": None if outcome.extraction is None else invoice_to_dict(outcome.extraction),
        "error": outcome.error,
        "raw_output": outcome.raw_output,
        **{field: model_fields.get(field) for field in _MODEL_FIELDS},
    }


def _append(path: Path, *rows: Mapping[str, Any]) -> None:
    if not rows:
        return
    with path.open("a", encoding="utf-8", newline="\n") as f:
        f.writelines(json.dumps(row, ensure_ascii=False) + "\n" for row in rows)
        f.flush()
        os.fsync(f.fileno())  # Google Drive trên Colab: dòng đã ghi phải còn khi phiên bị ngắt


def _open_checkpoint(path: Path | None, resume: bool, dataset: EvalDataset) -> dict[str, dict[str, Any]]:
    """Đọc checkpoint cho lần `resume`, bỏ dòng cuối ghi dở, rồi ghi lại file chỉ gồm dòng hợp lệ."""
    if path is None:
        return {}
    if not path.exists():
        path.parent.mkdir(parents=True, exist_ok=True)
        return {}
    if not resume:
        raise FileExistsError(
            f"Đã có checkpoint {path}: chạy với resume để đọc tiếp, hoặc xóa file để đo lại"
        )
    lines = path.read_text(encoding="utf-8").splitlines()
    rows: dict[str, dict[str, Any]] = {}
    for number, line in enumerate(lines, start=1):
        if not line.strip():
            continue
        try:
            row = json.loads(line)
        except json.JSONDecodeError:
            if number == len(lines):
                break  # tiến trình chết giữa lúc ghi dòng cuối: đọc lại tài liệu đó
            raise CheckpointError(f"Checkpoint {path} hỏng ở dòng {number}") from None
        rows[row["doc_id"]] = row
    unknown = sorted(rows.keys() - {doc.doc_id for doc in dataset.documents})
    if unknown:
        raise CheckpointError(
            f"Checkpoint {path} có tài liệu không thuộc bộ dữ liệu này: {', '.join(unknown[:5])}"
        )
    # Ghi ra file tạm rồi thay nguyên tử: chết giữa lúc ghi lại thì checkpoint cũ vẫn còn nguyên.
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(
        "".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows.values()),
        encoding="utf-8",
        newline="\n",
    )
    os.replace(tmp, path)
    return rows


async def _restore(
    doc: EvalDocument, row: Mapping[str, Any], verifier: EInvoiceVerificationPort | None
) -> DocumentOutcome:
    data = row.get("extraction")
    if data is None:
        return DocumentOutcome(doc, None, error=row.get("error"), raw_output=row.get("raw_output"))
    extraction = invoice_from_dict(data)
    return DocumentOutcome(
        doc, extraction, await _findings(extraction, verifier), raw_output=row.get("raw_output")
    )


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
