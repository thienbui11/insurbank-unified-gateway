"""Calibrate: ECE tính tay, chia chẵn/lẻ xác định, đếm ô từ lần chạy đã lưu, loại tài liệu lỗi."""

import json
from dataclasses import replace
from datetime import date
from decimal import Decimal
from pathlib import Path

import pytest

from evals.datagen.build import DatasetSet, build
from evals.ocr.__main__ import main
from evals.ocr.calibrate import (
    StoredExtraction,
    build_table,
    calibrate,
    expected_calibration_error,
    load_stored_extractions,
    render_calibration_markdown,
    split,
)
from evals.ocr.dataset import EvalDataset, load_dataset
from evals.ocr.report import SYNTHETIC_WARNING
from insurbank_ai.domain.invoice.confidence import CONFIDENCE_FIELDS, CheckSituation

BUILT_ON = date(2026, 12, 11)


@pytest.fixture(scope="module")
def golden_dataset(tmp_path_factory: pytest.TempPathFactory) -> EvalDataset:
    out = tmp_path_factory.mktemp("golden")
    return load_dataset(build(DatasetSet.GOLDEN, out=out, render=False).directory)


def _four_docs(dataset: EvalDataset) -> EvalDataset:
    wanted = {f"golden-H{i}" for i in (1, 2, 3, 4)}
    return replace(dataset, documents=tuple(d for d in dataset.documents if d.doc_id in wanted))


def _stored(dataset: EvalDataset, *, errors: frozenset[str] = frozenset()) -> list[StoredExtraction]:
    return [
        StoredExtraction(
            d.doc_id,
            None if d.doc_id in errors else d.truth,
            "ExtractorUnavailable: x" if d.doc_id in errors else None,
            "m",
            "sha256:abc",
            "ocr_invoice.v1",
        )
        for d in dataset.documents
    ]


def test_ece_perfectly_calibrated_is_zero() -> None:
    points = [(0.9, True)] * 9 + [(0.9, False)]
    assert expected_calibration_error(points) == pytest.approx(0.0, abs=1e-12)


def test_ece_known_value() -> None:
    points = [(0.9, True), (0.9, False), (0.1, False), (0.1, False)]
    assert expected_calibration_error(points) == pytest.approx(0.25)


def test_ece_of_no_points_is_zero_and_one_goes_in_last_bin() -> None:
    assert expected_calibration_error([]) == 0.0
    assert expected_calibration_error([(1.0, True)]) == pytest.approx(0.0)


def test_split_is_deterministic_even_odd() -> None:
    ids = ["golden-H1", "golden-H2", "cal-0003", "cal-0004", "x10"]
    build_ids, held = split(ids)
    assert build_ids == {"golden-H2", "cal-0004", "x10"}
    assert held == {"golden-H1", "cal-0003"}
    assert split(list(reversed(ids))) == (build_ids, held)
    with pytest.raises(ValueError, match="không kết thúc bằng số"):
        split(["abc"])


def test_build_table_counts_cells_from_stored_run(golden_dataset: EvalDataset) -> None:
    dataset = _four_docs(golden_dataset)
    table = build_table(dataset, _stored(dataset), built_on=BUILT_ON)

    assert (table.model, table.model_digest, table.prompt_version) == ("m", "sha256:abc", "ocr_invoice.v1")
    assert table.table_id == "m-ocr_invoice.v1"
    assert table.dataset_version == dataset.dataset_version
    # Chỉ H2 và H4 (số chẵn) vào bảng; đọc hoàn hảo nên mọi ô đúng hết.
    assert set(table.field_totals) == set(CONFIDENCE_FIELDS)
    assert all(c.n == 2 and c.hits == 2 for c in table.field_totals.values())
    assert all(c.hits == c.n for c in table.cells.values())
    assert sum(c.n for c in table.cells.values()) == 2 * len(CONFIDENCE_FIELDS)


def test_errors_are_excluded_from_table(golden_dataset: EvalDataset) -> None:
    dataset = _four_docs(golden_dataset)
    result = calibrate(dataset, _stored(dataset, errors=frozenset({"golden-H4"})), built_on=BUILT_ON)
    assert result.excluded_errors == 1
    assert (result.build_documents, result.held_out_documents) == (1, 2)
    assert all(c.n == 1 for c in result.table.field_totals.values())
    assert result.held_out_points == 2 * len(CONFIDENCE_FIELDS)


def test_missing_metadata_fails_unless_given(golden_dataset: EvalDataset) -> None:
    dataset = _four_docs(golden_dataset)
    bare = [replace(r, model=None, prompt_version=None) for r in _stored(dataset)]
    with pytest.raises(ValueError, match="--model"):
        build_table(dataset, bare, built_on=BUILT_ON)
    given = calibrate(dataset, bare, built_on=BUILT_ON, model="qwen", prompt_version="p1")
    assert given.table.table_id == "qwen-p1"


def test_cli_calibrate_writes_table_and_report(golden_dataset: EvalDataset, tmp_path: Path) -> None:
    assert main(["run", "--dataset", str(golden_dataset.directory), "--extractor", "fake:PERFECT"]) == 0
    run_dir = golden_dataset.directory / "reports" / "fake-PERFECT"
    assert len(load_stored_extractions(run_dir / "extractions.jsonl")) == 12
    out = tmp_path / "table.json"
    args = ["calibrate", "--dataset", str(golden_dataset.directory), "--run", str(run_dir), "--out", str(out)]
    # fake không ghi model/prompt: phải thất bại rõ ràng rồi chạy được khi truyền cờ.
    with pytest.raises(SystemExit, match="--model"):
        main(args)
    assert main([*args, "--model", "fake", "--prompt-version", "v0", "--built-on", "2026-12-11"]) == 0
    data = json.loads(out.read_text(encoding="utf-8"))
    assert data["table_id"] == "fake-v0" and data["built_on"] == "2026-12-11"
    assert out.with_name("table.report.md").read_text(encoding="utf-8").startswith(f"> {SYNTHETIC_WARNING}")


def _wrong_total(rows: list[StoredExtraction], *doc_ids: str) -> list[StoredExtraction]:
    """Cộng 1000 vào `total_amount` của các tài liệu nêu tên: đọc sai đúng một trường tiền."""
    out = []
    for r in rows:
        if r.doc_id in doc_ids and r.extraction is not None:
            r = replace(
                r, extraction=replace(r.extraction, total_amount=r.extraction.total_amount + Decimal(1000))
            )
        out.append(r)
    return out


def test_wrong_field_lowers_hits_in_recomputed_situation_cell(golden_dataset: EvalDataset) -> None:
    dataset = _four_docs(golden_dataset)
    clean = _stored(dataset)
    base = calibrate(dataset, clean, built_on=BUILT_ON).table
    # H2 (chẵn) đọc sai tổng tiền: bộ kiểm tra bắt lệch nên trường chuyển sang FLAGGED,
    # ô CROSS_CHECKED mất mẫu.
    bad = calibrate(dataset, _wrong_total(clean, "golden-H2"), built_on=BUILT_ON).table

    assert base.cells[("total_amount", CheckSituation.CROSS_CHECKED)].n == 1
    assert ("total_amount", CheckSituation.CROSS_CHECKED) not in bad.cells
    flagged = bad.cells[("total_amount", CheckSituation.FLAGGED)]
    assert (flagged.n, flagged.hits) == (2, 1)
    total = bad.field_totals["total_amount"]
    assert (total.n, total.hits) == (2, 1)
    assert bad.field_totals["subtotal"] == base.field_totals["subtotal"]


def test_wrong_held_out_document_does_not_leak_into_table(golden_dataset: EvalDataset) -> None:
    dataset = _four_docs(golden_dataset)
    clean = _stored(dataset)
    base = calibrate(dataset, clean, built_on=BUILT_ON)
    leaky = calibrate(dataset, _wrong_total(clean, "golden-H3"), built_on=BUILT_ON)

    assert leaky.table.cells == base.table.cells
    assert leaky.table.field_totals == base.table.field_totals
    # Bảng không đổi (tin 0,75 mọi trường) nhưng độ đúng giữ lại đổi: 18 điểm, 17 đúng.
    # ECE: cơ sở |1 - 0,75| = 0,25; lỗi H3 làm |17/18 - 0,75| = 7/36.
    assert base.table.ece == pytest.approx(0.25)
    assert leaky.table.ece == pytest.approx(7 / 36)


def test_ece_and_report_bins_match_hand_computation(golden_dataset: EvalDataset) -> None:
    dataset = _four_docs(golden_dataset)
    # H2 sai (dựng), H3 sai (giữ lại). Nửa giữ lại H1, H3 = 18 điểm. Mọi trường trừ total_amount có
    # n=2 hits=2 nên tin (2+1)/(2+2)=0,75 và đúng: 16 điểm. total_amount có tổng 1/2 nên tin 0,5; H1 đúng,
    # H3 sai nên độ đúng 0,5: 2 điểm. ECE = 16/18 * |1 - 0,75| + 2/18 * |0,5 - 0,5| = 4/18.
    result = calibrate(dataset, _wrong_total(_stored(dataset), "golden-H2", "golden-H3"), built_on=BUILT_ON)

    assert result.held_out_points == 18
    assert result.table.ece == pytest.approx(4 / 18)
    low, high = result.bins
    assert (low.n, low.mean_confidence, low.accuracy) == (2, pytest.approx(0.5), pytest.approx(0.5))
    assert (high.n, high.mean_confidence, high.accuracy) == (16, pytest.approx(0.75), pytest.approx(1.0))
    markdown = render_calibration_markdown(result)
    assert "| [0.5, 0.6) | 2 | 0.500 | 0.500 |" in markdown
    assert "| [0.7, 0.8) | 16 | 0.750 | 1.000 |" in markdown
    assert "ECE trên nửa giữ lại: 0.2222" in markdown


def test_metadata_flag_conflicting_with_stored_value_is_rejected(golden_dataset: EvalDataset) -> None:
    dataset = _four_docs(golden_dataset)
    stored = _stored(dataset)
    for flag, other in (("model", "x"), ("prompt_version", "x"), ("model_digest", "sha256:other")):
        with pytest.raises(ValueError, match=flag):
            calibrate(dataset, stored, built_on=BUILT_ON, **{flag: other})


def test_metadata_flag_equal_to_stored_value_is_accepted(golden_dataset: EvalDataset) -> None:
    dataset = _four_docs(golden_dataset)
    table = calibrate(
        dataset,
        _stored(dataset),
        built_on=BUILT_ON,
        model="m",
        model_digest="sha256:abc",
        prompt_version="ocr_invoice.v1",
    ).table
    assert (table.model, table.model_digest, table.prompt_version) == ("m", "sha256:abc", "ocr_invoice.v1")


def test_metadata_flag_is_fallback_only_when_run_did_not_record_it(golden_dataset: EvalDataset) -> None:
    dataset = _four_docs(golden_dataset)
    unrecorded = [
        replace(r, model=None, prompt_version=None, model_digest=None, digest_recorded=False)
        for r in _stored(dataset)
    ]
    table = calibrate(
        dataset, unrecorded, built_on=BUILT_ON, model="q", model_digest="sha256:d", prompt_version="p"
    ).table
    assert (table.model, table.model_digest, table.prompt_version) == ("q", "sha256:d", "p")

    # Gemini: khóa digest có mặt với giá trị null là giá trị đã ghi; cờ digest không được lấp vào.
    gemini = [replace(r, model_digest=None) for r in _stored(dataset)]
    assert calibrate(dataset, gemini, built_on=BUILT_ON).table.model_digest is None
    with pytest.raises(ValueError, match="model_digest"):
        calibrate(dataset, gemini, built_on=BUILT_ON, model_digest="sha256:d")
