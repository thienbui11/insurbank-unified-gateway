"""Bảng độ tin cậy đo thật: tra (trường, tình huống kiểm tra) ra độ chính xác đã đo cho đúng một
bộ model + digest + prompt. Task 12 dựng bảng từ eval; module này chỉ nạp và tra, chỉ dùng thư viện chuẩn.

Công thức: `(hits + 1) / (n + 2)` (làm mượt Laplace) để ô ít mẫu không ra 0 hoặc 1 tuyệt đối. Ô có
n < 20 hoặc không tồn tại thì dùng tổng của cả trường (cùng công thức). Bảng chỉ có giá trị với đúng
model, digest và prompt đã đo: lệch một thứ là không dùng, trả None thay vì đoán.
"""

import json
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from datetime import date
from pathlib import Path
from typing import Any, Final

from insurbank_ai.application.ports.vision import ExtractionResult
from insurbank_ai.domain.invoice.confidence import CONFIDENCE_FIELDS, CheckSituation

MIN_CELL_SAMPLES: Final = 20
"""Dưới ngưỡng này ô quá ít mẫu, dùng tổng của trường."""


@dataclass(frozen=True)
class Cell:
    n: int
    hits: int

    def __post_init__(self) -> None:
        if self.n < 0 or not 0 <= self.hits <= self.n:
            raise ValueError(f"Cell không hợp lệ: n={self.n}, hits={self.hits}")

    @property
    def value(self) -> float:
        return (self.hits + 1) / (self.n + 2)


@dataclass(frozen=True)
class ConfidenceTable:
    table_id: str
    model: str
    model_digest: str | None
    prompt_version: str
    dataset_version: str
    built_on: date
    ece: float
    """Expected calibration error đo lúc dựng bảng; thống kê nên dùng float."""
    cells: Mapping[tuple[str, CheckSituation], Cell]
    field_totals: Mapping[str, Cell]

    def matches(self, model: str | None, model_digest: str | None, prompt_version: str | None) -> bool:
        """Khớp tuyệt đối cả ba. Digest `None == None` là khớp (Gemini không có digest)."""
        if model is None or prompt_version is None:
            return False
        return (
            model == self.model
            and model_digest == self.model_digest
            and prompt_version == self.prompt_version
        )

    def confidence(self, field: str, situation: CheckSituation) -> float:
        cell = self.cells.get((field, situation))
        if cell is None or cell.n < MIN_CELL_SAMPLES:
            return self.field_totals[field].value
        return cell.value


def table_to_dict(table: ConfidenceTable) -> dict[str, object]:
    return {
        "table_id": table.table_id,
        "model": table.model,
        "model_digest": table.model_digest,
        "prompt_version": table.prompt_version,
        "dataset_version": table.dataset_version,
        "built_on": table.built_on.isoformat(),
        "ece": table.ece,
        "cells": [
            {"field": f, "situation": s.value, "n": c.n, "hits": c.hits}
            for (f, s), c in sorted(table.cells.items(), key=lambda kv: (kv[0][0], kv[0][1].value))
        ],
        "field_totals": {f: {"n": c.n, "hits": c.hits} for f, c in sorted(table.field_totals.items())},
    }


def table_from_dict(data: Mapping[str, Any]) -> ConfidenceTable:
    """Dựng bảng từ JSON; dữ liệu sai hình dạng hoặc thiếu trường trọng yếu thì ném `ValueError`."""
    try:
        totals = {str(f): Cell(int(c["n"]), int(c["hits"])) for f, c in data["field_totals"].items()}
        missing = [f for f in CONFIDENCE_FIELDS if f not in totals]
        if missing:
            raise ValueError(f"thiếu tổng theo trường: {missing}")
        cells = {
            (str(c["field"]), CheckSituation(c["situation"])): Cell(int(c["n"]), int(c["hits"]))
            for c in data["cells"]
        }
        digest = data["model_digest"]
        return ConfidenceTable(
            table_id=str(data["table_id"]),
            model=str(data["model"]),
            model_digest=None if digest is None else str(digest),
            prompt_version=str(data["prompt_version"]),
            dataset_version=str(data["dataset_version"]),
            built_on=date.fromisoformat(data["built_on"]),
            ece=float(data["ece"]),
            cells=cells,
            field_totals=totals,
        )
    except ValueError:
        raise
    except (KeyError, TypeError, AttributeError) as exc:
        raise ValueError(f"bảng độ tin cậy sai hình dạng: {exc!r}") from exc


def load_tables(directory: Path) -> tuple[ConfidenceTable, ...]:
    """Nạp mọi `*.json` trong thư mục, sắp theo tên file. Thư mục thiếu hoặc rỗng cho `()`.

    Bảng là tài nguyên đóng gói cùng wheel: file hỏng phải làm dịch vụ lỗi ngay lúc khởi động,
    nên lỗi từ `table_from_dict` được để nổi lên.
    """
    if not directory.is_dir():
        return ()
    tables = [
        table_from_dict(json.loads(path.read_text(encoding="utf-8")))
        for path in sorted(directory.glob("*.json"))
    ]
    return tuple(sorted(tables, key=lambda t: (t.built_on, t.table_id)))


def field_confidence(
    tables: Sequence[ConfidenceTable],
    result: ExtractionResult,
    situations: Mapping[str, CheckSituation],
) -> tuple[dict[str, float | None], str | None]:
    """Độ tin cậy từng trường trọng yếu và `table_id` đã dùng; không bảng khớp thì toàn `None`.

    Nhiều bảng khớp: lấy bảng có `built_on` mới nhất, hòa thì `table_id` nhỏ hơn (xác định, không
    phụ thuộc thứ tự đầu vào).
    """
    matching = [
        t for t in tables if t.matches(result.model_version, result.model_digest, result.prompt_version)
    ]
    if not matching:
        return dict.fromkeys(CONFIDENCE_FIELDS), None
    best = min(matching, key=lambda t: (-t.built_on.toordinal(), t.table_id))
    return {f: best.confidence(f, situations[f]) for f in CONFIDENCE_FIELDS}, best.table_id
