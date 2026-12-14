"""Bảng độ tin cậy lúc chạy: làm mượt Laplace, rơi về tổng theo trường, khớp model + digest + prompt."""

import json
from datetime import date
from pathlib import Path

import pytest

import insurbank_ai
from insurbank_ai.application.ocr.confidence_table import (
    Cell,
    ConfidenceTable,
    field_confidence,
    load_tables,
    table_from_dict,
    table_to_dict,
)
from insurbank_ai.application.ports.vision import ExtractionResult
from insurbank_ai.domain.invoice.confidence import CONFIDENCE_FIELDS, CheckSituation
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType


def _table(
    *,
    table_id: str = "t1",
    model: str = "gemini-x",
    digest: str | None = None,
    prompt: str = "invoice.v1",
    built_on: date = date(2026, 12, 1),
    cells: dict[tuple[str, CheckSituation], Cell] | None = None,
) -> ConfidenceTable:
    return ConfidenceTable(
        table_id=table_id,
        model=model,
        model_digest=digest,
        prompt_version=prompt,
        dataset_version="ds1",
        built_on=built_on,
        ece=0.02,
        cells=cells or {},
        field_totals={f: Cell(48, 40) for f in CONFIDENCE_FIELDS},
    )


def _result(
    model: str | None = "gemini-x", digest: str | None = None, prompt: str | None = "invoice.v1"
) -> ExtractionResult:
    return ExtractionResult(
        extraction=InvoiceExtraction(invoice_type=InvoiceType.HOSPITAL),
        extractor_id="gemini",
        raw_output="{}",
        model_version=model,
        prompt_version=prompt,
        model_digest=digest,
    )


def _all(situation: CheckSituation) -> dict[str, CheckSituation]:
    return {f: situation for f in CONFIDENCE_FIELDS}


def test_laplace_smoothing() -> None:
    table = _table(cells={("total_amount", CheckSituation.CROSS_CHECKED): Cell(98, 97)})
    assert table.confidence("total_amount", CheckSituation.CROSS_CHECKED) == pytest.approx(0.98)


def test_small_cell_uses_field_total() -> None:
    table = _table(cells={("total_amount", CheckSituation.CROSS_CHECKED): Cell(19, 19)})
    assert table.confidence("total_amount", CheckSituation.CROSS_CHECKED) == pytest.approx(41 / 50)


def test_cell_with_exactly_20_samples_is_used() -> None:
    table = _table(cells={("total_amount", CheckSituation.CROSS_CHECKED): Cell(20, 20)})
    assert table.confidence("total_amount", CheckSituation.CROSS_CHECKED) == pytest.approx(21 / 22)


def test_unknown_cell_uses_field_total() -> None:
    table = _table()
    assert table.confidence("buyer_name", CheckSituation.UNCHECKED) == pytest.approx(41 / 50)


def test_no_matching_table_gives_all_none() -> None:
    table = _table(digest="sha256:aaa", model="qwen")
    situations = _all(CheckSituation.UNCHECKED)
    wrong_digest = _result(model="qwen", digest="sha256:bbb")
    wrong_prompt = _result(model="qwen", digest="sha256:aaa", prompt="invoice.v2")
    for result in (wrong_digest, wrong_prompt, _result(model=None), _result(prompt=None)):
        values, table_id = field_confidence([table], result, situations)
        assert table_id is None
        assert values == dict.fromkeys(CONFIDENCE_FIELDS)
    assert field_confidence([], _result(), situations)[1] is None


def test_gemini_table_matches_with_none_digest() -> None:
    table = _table()
    values, table_id = field_confidence([table], _result(), _all(CheckSituation.UNCHECKED))
    assert table_id == "t1"
    assert set(values) == set(CONFIDENCE_FIELDS)
    assert values["total_amount"] == pytest.approx(41 / 50)


def test_latest_built_on_wins_then_table_id() -> None:
    old = _table(table_id="a", built_on=date(2026, 11, 1))
    new_b = _table(table_id="b", built_on=date(2026, 12, 5))
    new_c = _table(table_id="c", built_on=date(2026, 12, 5))
    _, table_id = field_confidence([new_c, old, new_b], _result(), _all(CheckSituation.UNCHECKED))
    assert table_id == "b"


def test_round_trip_dict() -> None:
    table = _table(
        digest="sha256:abc",
        cells={
            ("total_amount", CheckSituation.CROSS_CHECKED): Cell(98, 97),
            ("buyer_name", CheckSituation.UNCHECKED): Cell(30, 20),
        },
    )
    data = json.loads(json.dumps(table_to_dict(table)))
    assert table_from_dict(data) == table


@pytest.mark.parametrize(
    "mutate",
    [
        lambda d: d["field_totals"].pop("buyer_name"),
        lambda d: d["cells"].append({"field": "x", "situation": "NOPE", "n": 1, "hits": 1}),
        lambda d: d["cells"].append({"field": "x", "situation": "UNCHECKED", "n": 1, "hits": 2}),
        lambda d: d["cells"].append({"field": "x", "situation": "UNCHECKED", "n": -1, "hits": 0}),
    ],
)
def test_invalid_data_raises_value_error(mutate) -> None:  # type: ignore[no-untyped-def]
    data = json.loads(json.dumps(table_to_dict(_table())))
    mutate(data)
    with pytest.raises(ValueError):
        table_from_dict(data)


def test_load_tables(tmp_path: Path) -> None:
    assert load_tables(tmp_path / "missing") == ()
    assert load_tables(tmp_path) == ()
    for name, tid in (("z.json", "b"), ("a.json", "a")):
        (tmp_path / name).write_text(json.dumps(table_to_dict(_table(table_id=tid))), encoding="utf-8")
    (tmp_path / ".gitkeep").write_text("", encoding="utf-8")
    assert [t.table_id for t in load_tables(tmp_path)] == ["a", "b"]
    (tmp_path / "bad.json").write_text("{}", encoding="utf-8")
    with pytest.raises(ValueError):
        load_tables(tmp_path)


def test_packaged_tables_load_and_cover_the_calibrated_fallback_model() -> None:
    """Bảng đóng gói hỏng làm dịch vụ chết lúc khởi động, nên bắt ở đây trước khi build image.

    Bảng 8b-instruct + prompt v3 đo trên Colab T4 ngày 14/12/2026 (thiết kế OCR 6.1). Digest phải khớp
    digest Ollama trả về, không thì `field_confidence` âm thầm thành `null`.
    """
    packaged = Path(insurbank_ai.__file__).parent / "resources" / "confidence"
    tables = {t.table_id: t for t in load_tables(packaged)}

    table = tables["qwen3-vl-8b-instruct-v3"]
    assert table.matches(
        "qwen3-vl:8b-instruct",
        "70e58e37beb15464e19aa903dedb2cba828b89c0fb186f75ff2738c7347b96eb",
        "v3",
    )
    assert table.ece <= 0.05
    assert set(table.field_totals) == set(CONFIDENCE_FIELDS)
