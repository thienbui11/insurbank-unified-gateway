"""Ghi `report.json` (máy đọc) và `report.md` (người đọc) từ cùng một `Report`.

Dòng đầu `report.md` và trường `warning` của `report.json` luôn là cảnh báo ở mục 6.4 của thiết kế.
"""

import json
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path
from typing import Final

from evals.datagen.spec import SCHEMA_VERSION
from evals.ocr.dataset import EvalDataset
from evals.ocr.metrics import (
    ALL,
    CRITICAL_FIELDS,
    EXTRA_FIELDS,
    LINE_COUNT,
    LINE_FIELDS,
    Ratio,
    Summary,
    is_leaked,
    summarize_by_profile,
)
from evals.ocr.runner import RunResult
from insurbank_ai.application.ocr.codec import invoice_to_dict

REPORT_SCHEMA_VERSION: Final = "1"
SYNTHETIC_WARNING: Final = (
    "Điểm đo trên ảnh tổng hợp, kể cả biến dạng phối cảnh, nền giấy và bóng đổ mô phỏng, **có thể cao "
    "hơn thực tế**. Ảnh chụp thật có ánh sáng, nếp gấp, mực và camera đa dạng hơn những gì bộ sinh mô "
    "phỏng. Bộ dữ liệu không có ảnh chụp thật: Thien chốt ngày 05/12/2026 dùng mô phỏng thay cho in và "
    "chụp."
)
"""Thiết kế OCR, mục 6.4: bắt buộc trong mọi báo cáo, chỉ định nghĩa ở đây."""

FIELD_ORDER: Final = (*CRITICAL_FIELDS, LINE_COUNT, *(f"line_items.{f}" for f in LINE_FIELDS), *EXTRA_FIELDS)
_LIST_LIMIT: Final = 20


@dataclass(frozen=True)
class Report:
    dataset_version: str
    set_name: str
    input_kind: str
    extractor_id: str
    model_version: str | None
    prompt_version: str | None
    generated_at: datetime
    summaries: dict[str, Summary]
    errors: tuple[tuple[str, str], ...]
    leaked_documents: tuple[str, ...]

    @property
    def documents(self) -> int:
        return self.summaries[ALL].documents


def build_report(dataset: EvalDataset, result: RunResult, generated_at: datetime) -> Report:
    return Report(
        dataset_version=dataset.dataset_version,
        set_name=dataset.set_name,
        input_kind="png" if dataset.rendered else "html",
        extractor_id=result.extractor_id,
        model_version=result.model_version,
        prompt_version=result.prompt_version,
        generated_at=generated_at,
        summaries=summarize_by_profile(result.outcomes),
        errors=tuple((o.document.doc_id, o.error) for o in result.outcomes if o.error is not None),
        leaked_documents=tuple(o.document.doc_id for o in result.outcomes if is_leaked(o)),
    )


# ----- JSON -----


def _ratio(ratio: Ratio) -> dict[str, object]:
    return {"hits": ratio.hits, "total": ratio.total, "rate": ratio.rate}


def summary_to_dict(summary: Summary) -> dict[str, object]:
    accuracy = summary.field_accuracy
    return {
        "documents": summary.documents,
        "errors": summary.errors,
        "document_accuracy": _ratio(summary.document_accuracy),
        "field_accuracy": {name: _ratio(accuracy[name]) for name in FIELD_ORDER if name in accuracy},
        "tampering": {
            kind.value: {
                "documents": stats.documents,
                "caught": stats.caught,
                "recall": stats.recall.rate,
                "unexpected_codes": stats.unexpected_codes,
            }
            for kind, stats in summary.kinds.items()
        },
        "clean_documents": summary.clean_documents,
        "false_positive_documents": summary.false_positive_documents,
        "false_positive_codes": summary.false_positive_codes,
        "caught_read_errors": summary.caught_read_errors,
        "leak": _ratio(summary.leak),
        "not_yet_detectable": {kind.value: n for kind, n in summary.not_yet_detectable.items()},
    }


def report_to_dict(report: Report) -> dict[str, object]:
    return {
        "report_schema_version": REPORT_SCHEMA_VERSION,
        "warning": SYNTHETIC_WARNING,
        "dataset_version": report.dataset_version,
        "set": report.set_name,
        "input": report.input_kind,
        "spec_schema_version": SCHEMA_VERSION,
        "extractor_id": report.extractor_id,
        "model_version": report.model_version,
        "prompt_version": report.prompt_version,
        "generated_at": report.generated_at.isoformat(),
        "documents": report.documents,
        "summary": {group: summary_to_dict(s) for group, s in report.summaries.items()},
        "errors": [{"doc_id": doc_id, "error": error} for doc_id, error in report.errors],
        "leaked_documents": list(report.leaked_documents),
    }


# ----- Markdown -----


def _pct(ratio: Ratio) -> str:
    rate = ratio.rate
    return "n/a" if rate is None else f"{ratio.hits}/{ratio.total} ({rate:.1%})"


def _ids(doc_ids: tuple[str, ...]) -> str:
    return ", ".join(doc_ids[:_LIST_LIMIT]) + (" …" if len(doc_ids) > _LIST_LIMIT else "")


def render_markdown(report: Report) -> str:
    groups = list(report.summaries)
    overall = report.summaries[ALL]
    lines = [
        f"> {SYNTHETIC_WARNING}",
        "",
        f"# Báo cáo OCR: {report.extractor_id} trên {report.set_name} ({report.dataset_version})",
        "",
        f"- Đầu vào: {report.input_kind}, {report.documents} tài liệu, đặc tả schema {SCHEMA_VERSION}",
        f"- Model: {report.model_version or '-'}, prompt: {report.prompt_version or '-'}",
        f"- Thời điểm chạy (UTC): {report.generated_at.isoformat()}",
        "",
        "## Tóm tắt",
        "",
        "| Nhóm | Tài liệu | Lỗi extractor | Đúng mọi trường trọng yếu | FP (tài liệu sạch) | Lọt qua |",
        "| --- | --- | --- | --- | --- | --- |",
    ]
    for group, s in report.summaries.items():
        lines.append(
            f"| {group} | {s.documents} | {s.errors} | {_pct(s.document_accuracy)} "
            f"| {s.false_positive_documents}/{s.clean_documents} | {_pct(s.leak)} |"
        )

    lines += ["", "## Độ chính xác theo trường", "", f"| Trường | {' | '.join(groups)} |"]
    lines.append("| --- |" + " --- |" * len(groups))
    for name in FIELD_ORDER:
        if name not in overall.field_accuracy:
            continue
        cells = [
            _pct(s.field_accuracy[name]) if name in s.field_accuracy else "n/a"
            for s in report.summaries.values()
        ]
        lines.append(f"| `{name}` | {' | '.join(cells)} |")

    lines += [
        "",
        "## Phát hiện giả mạo (mọi hồ sơ ảnh)",
        "",
        "| Loại | Tài liệu | Bắt được | Recall | Mã ngoài dự kiến |",
        "| --- | --- | --- | --- | --- |",
    ]
    for kind, stats in overall.kinds.items():
        lines.append(
            f"| `{kind.value}` | {stats.documents} | {stats.caught} | {_pct(stats.recall)} "
            f"| {stats.unexpected_codes} |"
        )
    for kind, count in overall.not_yet_detectable.items():
        lines.append(f"| `{kind.value}` | {count} | chưa có bộ phát hiện | - | - |")

    lines += [
        "",
        "- Tài liệu sạch có mã vì extractor đọc sai (bộ kiểm tra bắt được lỗi đọc): "
        f"{overall.caught_read_errors}",
    ]
    if report.leaked_documents:
        lines.append(f"- Tài liệu lọt qua ({len(report.leaked_documents)}): {_ids(report.leaked_documents)}")
    if report.errors:
        lines.append(f"- Lỗi extractor ({len(report.errors)}): {_ids(tuple(d for d, _ in report.errors))}")
    return "\n".join(lines) + "\n"


def _extraction_rows(result: RunResult) -> str:
    rows = (
        {
            "doc_id": o.document.doc_id,
            "extraction": None if o.extraction is None else invoice_to_dict(o.extraction),
            "error": o.error,
            "raw_output": o.raw_output,
            "model": result.model_version,
            "model_digest": result.model_digest,
            "prompt_version": result.prompt_version,
        }
        for o in result.outcomes
    )
    return "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows)


def write_report(directory: Path, report: Report, result: RunResult | None = None) -> tuple[Path, Path]:
    """Ghi `report.json` và `report.md`; có `result` thì ghi thêm `extractions.jsonl` (mỗi dòng một tài liệu)
    để kiểm toán model đọc gì, kể cả khi lỗi.
    """
    directory.mkdir(parents=True, exist_ok=True)
    json_path, md_path = directory / "report.json", directory / "report.md"
    json_path.write_text(
        json.dumps(report_to_dict(report), ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
        newline="\n",
    )
    md_path.write_text(render_markdown(report), encoding="utf-8", newline="\n")
    if result is not None:
        (directory / "extractions.jsonl").write_text(_extraction_rows(result), encoding="utf-8", newline="\n")
    return json_path, md_path
