"""Dựng bảng độ tin cậy từng trường từ một lần chạy eval đã lưu (`extractions.jsonl`), kèm ECE.

Không gọi model: mỗi tài liệu được tính lại tình huống kiểm tra (`validate_detailed` + sổ đăng ký
HĐĐT của bộ dữ liệu), còn trường đúng hay sai lấy từ `field_checks` của bộ chấm. Như vậy bảng đo
đúng thứ runtime sẽ tra: (trường, tình huống) -> tỉ lệ đúng.

Chia đôi theo số cuối của `doc_id`: chẵn để dựng bảng, lẻ để giữ lại. ECE chỉ tính trên nửa giữ lại
(bảng chưa từng thấy các tài liệu đó), nếu tính trên chính nửa dựng bảng thì số đo bị lạc quan. Cách
chia theo `doc_id` là xác định, không dùng số ngẫu nhiên nên chạy lại ra cùng kết quả.
"""

import asyncio
import json
import math
import re
from collections.abc import Sequence
from dataclasses import dataclass, replace
from datetime import date
from pathlib import Path
from typing import Final

from evals.ocr.dataset import EvalDataset, EvalDocument
from evals.ocr.metrics import field_checks
from evals.ocr.report import SYNTHETIC_WARNING
from insurbank_ai.application.ocr.codec import invoice_from_dict
from insurbank_ai.application.ocr.confidence_table import Cell, ConfidenceTable, table_to_dict
from insurbank_ai.application.ports.einvoice import EInvoiceVerificationPort
from insurbank_ai.domain.invoice.confidence import CONFIDENCE_FIELDS, CheckSituation, field_situations
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.validation import validate_detailed
from insurbank_ai.domain.invoice.verification import VerificationResult
from insurbank_ai.infrastructure.einvoice.json_registry import JsonEInvoiceRegistry

ECE_BINS: Final = 10
_TRAILING_DIGITS: Final = re.compile(r"(\d+)$")
_Point = tuple[float, bool]


@dataclass(frozen=True)
class StoredExtraction:
    """Một dòng `extractions.jsonl`. `extraction=None` nghĩa là extractor lỗi ở tài liệu đó."""

    doc_id: str
    extraction: InvoiceExtraction | None
    error: str | None
    model: str | None
    model_digest: str | None
    prompt_version: str | None
    digest_recorded: bool = True
    """False khi dòng không có khóa `model_digest` (khác với giá trị `null` hợp lệ của Gemini)."""


@dataclass(frozen=True)
class ReliabilityBin:
    lower: float
    upper: float
    n: int
    mean_confidence: float
    accuracy: float


@dataclass(frozen=True)
class Calibration:
    table: ConfidenceTable
    build_documents: int
    held_out_documents: int
    held_out_points: int
    excluded_errors: int
    bins: tuple[ReliabilityBin, ...]


def load_stored_extractions(path: Path) -> tuple[StoredExtraction, ...]:
    rows = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        row = json.loads(line)
        extraction = row["extraction"]
        rows.append(
            StoredExtraction(
                doc_id=row["doc_id"],
                extraction=None if extraction is None else invoice_from_dict(extraction),
                error=row.get("error"),
                model=row.get("model"),
                model_digest=row.get("model_digest"),
                prompt_version=row.get("prompt_version"),
                digest_recorded="model_digest" in row,
            )
        )
    return tuple(rows)


def _doc_number(doc_id: str) -> int:
    match = _TRAILING_DIGITS.search(doc_id)
    if match is None:
        raise ValueError(f"doc_id không kết thúc bằng số, không chia được chẵn/lẻ: {doc_id!r}")
    return int(match.group(1))


def split(doc_ids: Sequence[str]) -> tuple[frozenset[str], frozenset[str]]:
    """(dựng, giữ lại): số cuối của `doc_id` chẵn thì dựng bảng, lẻ thì giữ lại để đo ECE."""
    build = frozenset(d for d in doc_ids if _doc_number(d) % 2 == 0)
    return build, frozenset(doc_ids) - build


def reliability_bins(points: Sequence[_Point], bins: int = ECE_BINS) -> tuple[ReliabilityBin, ...]:
    """Chia [0, 1] thành `bins` khoảng bằng nhau (giá trị 1,0 vào khoảng cuối); chỉ trả khoảng không rỗng."""
    if bins < 1:
        raise ValueError("bins phải >= 1")
    grouped: dict[int, list[_Point]] = {}
    for confidence, ok in points:
        if not 0.0 <= confidence <= 1.0:
            raise ValueError(f"độ tin cậy ngoài [0, 1]: {confidence}")
        grouped.setdefault(min(int(confidence * bins), bins - 1), []).append((confidence, ok))
    return tuple(
        ReliabilityBin(
            lower=index / bins,
            upper=(index + 1) / bins,
            n=len(group),
            mean_confidence=math.fsum(c for c, _ in group) / len(group),
            accuracy=sum(1 for _, ok in group if ok) / len(group),
        )
        for index, group in sorted(grouped.items())
    )


def expected_calibration_error(points: Sequence[_Point], bins: int = ECE_BINS) -> float:
    """ECE = tổng theo khoảng của (n_khoảng / N) * |độ đúng - độ tin trung bình|.

    Ví dụ `(0.9, True), (0.9, False), (0.1, False), (0.1, False)`: khoảng [0,9; 1,0) có độ đúng 0,5,
    độ tin 0,9, trọng số 0,5 cho 0,2; khoảng [0,1; 0,2) có độ đúng 0, độ tin 0,1, trọng số 0,5 cho
    0,05; tổng 0,25. Không có điểm nào thì trả 0,0 (không có gì để sai lệch; người gọi phải tự kiểm
    số điểm trước khi coi 0,0 là "hiệu chỉnh tốt").
    """
    if not points:
        return 0.0
    total = len(points)
    return math.fsum(
        b.n / total * abs(b.accuracy - b.mean_confidence) for b in reliability_bins(points, bins)
    )


def _unique(rows: Sequence[StoredExtraction], attribute: str) -> str | None:
    values = {v for r in rows if (v := getattr(r, attribute)) is not None}
    if len(values) > 1:
        raise ValueError(f"lần chạy trộn nhiều {attribute}: {sorted(values)}")
    return next(iter(values), None)


def _resolve(name: str, flag: str | None, stored: str | None, recorded: bool = False) -> str | None:
    """Giá trị đã ghi trong lần chạy luôn thắng; cờ chỉ là phương án dự phòng khi lần chạy không ghi.

    Cờ khác giá trị đã ghi thì lỗi: bảng gắn nhãn sai model sẽ bị runtime khớp với model nó chưa từng đo.
    """
    if flag is None:
        return stored
    if stored is None and not recorded:
        return flag
    if flag != stored:
        raise ValueError(f"cờ {name}={flag!r} khác giá trị lần chạy đã ghi ({stored!r}); không ghi đè")
    return stored


def _table_id(model: str, prompt_version: str) -> str:
    return re.sub(r"[^A-Za-z0-9._-]+", "-", f"{model}-{prompt_version}").strip("-")


async def _verify_all(
    verifier: EInvoiceVerificationPort, extractions: Sequence[InvoiceExtraction]
) -> list[VerificationResult]:
    return [await verifier.verify(x) for x in extractions]


def _situations_and_checks(
    documents: Sequence[tuple[EvalDocument, InvoiceExtraction]], verifier: EInvoiceVerificationPort
) -> list[list[tuple[str, CheckSituation, bool]]]:
    verifications = asyncio.run(_verify_all(verifier, [x for _, x in documents]))
    result = []
    for (document, extraction), verification in zip(documents, verifications, strict=True):
        situations = field_situations(extraction, validate_detailed(extraction), verification)
        correct = dict(field_checks(document.truth, extraction))
        result.append([(f, situations[f], correct[f]) for f in CONFIDENCE_FIELDS])
    return result


def calibrate(
    dataset: EvalDataset,
    extractions: Sequence[StoredExtraction],
    *,
    built_on: date,
    verifier: EInvoiceVerificationPort | None = None,
    model: str | None = None,
    model_digest: str | None = None,
    prompt_version: str | None = None,
) -> Calibration:
    """Dựng bảng từ nửa chẵn và đo ECE trên nửa lẻ.

    Metadata (model, digest, prompt) lấy từ lần chạy đã lưu; tham số truyền vào ghi đè khi artifact
    thiếu. `model` và `prompt_version` bắt buộc phải xác định được (không đoán). Digest có thể `None`
    thật (Gemini không có digest), khi đó bảng chỉ khớp lúc chạy với digest `None`.
    """
    by_id = {d.doc_id: d for d in dataset.documents}
    unknown = sorted({r.doc_id for r in extractions} - by_id.keys())
    if unknown:
        raise ValueError(f"extractions có tài liệu ngoài bộ dữ liệu: {unknown[:5]}")
    model = _resolve("model", model, _unique(extractions, "model"))
    prompt_version = _resolve("prompt_version", prompt_version, _unique(extractions, "prompt_version"))
    if any(r.digest_recorded for r in extractions):
        # Digest `None` đã ghi là giá trị thật (Gemini): cờ không được ghi đè, chỉ được trùng.
        model_digest = _resolve("model_digest", model_digest, _unique(extractions, "model_digest"), True)
    if model is None or prompt_version is None:
        raise ValueError(
            "lần chạy không ghi model hoặc prompt_version: truyền --model và --prompt-version, không đoán"
        )

    usable = [(by_id[r.doc_id], r.extraction) for r in extractions if r.extraction is not None]
    excluded = len(extractions) - len(usable)
    build_ids, held_ids = split([d.doc_id for d, _ in usable])
    verifier = verifier or JsonEInvoiceRegistry(dataset.directory / "einvoice_registry.json")
    rows = _situations_and_checks(usable, verifier)

    cell_counts: dict[tuple[str, CheckSituation], list[int]] = {}
    total_counts = {f: [0, 0] for f in CONFIDENCE_FIELDS}
    for (document, _), fields in zip(usable, rows, strict=True):
        if document.doc_id not in build_ids:
            continue
        for field, situation, ok in fields:
            for counter in (cell_counts.setdefault((field, situation), [0, 0]), total_counts[field]):
                counter[0] += 1
                counter[1] += int(ok)
    table = ConfidenceTable(
        table_id=_table_id(model, prompt_version),
        model=model,
        model_digest=model_digest,
        prompt_version=prompt_version,
        dataset_version=dataset.dataset_version,
        built_on=built_on,
        ece=0.0,
        cells={key: Cell(n, hits) for key, (n, hits) in cell_counts.items()},
        field_totals={f: Cell(n, hits) for f, (n, hits) in total_counts.items()},
    )
    points = [
        (table.confidence(field, situation), ok)
        for (document, _), fields in zip(usable, rows, strict=True)
        if document.doc_id in held_ids
        for field, situation, ok in fields
    ]
    return Calibration(
        table=replace(table, ece=expected_calibration_error(points)),
        build_documents=len(build_ids),
        held_out_documents=len(held_ids),
        held_out_points=len(points),
        excluded_errors=excluded,
        bins=reliability_bins(points),
    )


def build_table(
    dataset: EvalDataset, extractions: Sequence[StoredExtraction], *, built_on: date
) -> ConfidenceTable:
    return calibrate(dataset, extractions, built_on=built_on).table


def render_calibration_markdown(calibration: Calibration) -> str:
    t = calibration.table
    lines = [
        f"> {SYNTHETIC_WARNING}",
        "",
        f"# Hiệu chỉnh độ tin cậy: {t.table_id} trên {t.dataset_version}",
        "",
        f"- Model: {t.model}, digest: {t.model_digest or '-'}, prompt: {t.prompt_version}",
        f"- Tài liệu dựng bảng (số cuối chẵn): {calibration.build_documents}",
        f"- Tài liệu giữ lại để đo ECE (số cuối lẻ): {calibration.held_out_documents}"
        f" ({calibration.held_out_points} điểm trường)",
        f"- Tài liệu extractor lỗi, loại khỏi cả hai nửa: {calibration.excluded_errors}",
        f"- ECE trên nửa giữ lại: {t.ece:.4f}",
        "",
        "## Biểu đồ độ tin cậy theo khoảng",
        "",
        "| Khoảng | Số điểm | Độ tin trung bình | Độ đúng thực tế |",
        "| --- | --- | --- | --- |",
    ]
    for b in calibration.bins:
        lines.append(
            f"| [{b.lower:.1f}, {b.upper:.1f}) | {b.n} | {b.mean_confidence:.3f} | {b.accuracy:.3f} |"
        )
    return "\n".join(lines) + "\n"


def write_calibration(out: Path, calibration: Calibration) -> tuple[Path, Path]:
    """Ghi bảng JSON tại `out` và báo cáo `<out>.report.md` cạnh nó."""
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(
        json.dumps(table_to_dict(calibration.table), ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
        newline="\n",
    )
    report = out.with_name(f"{out.stem}.report.md")
    report.write_text(render_calibration_markdown(calibration), encoding="utf-8", newline="\n")
    return out, report
