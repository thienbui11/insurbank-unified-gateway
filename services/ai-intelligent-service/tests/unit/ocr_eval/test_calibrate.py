"""Calibrate: ECE tính tay, chia chẵn/lẻ xác định, đếm ô từ lần chạy đã lưu, loại tài liệu lỗi."""

import json
from dataclasses import replace
from datetime import date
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
    split,
)
from evals.ocr.dataset import EvalDataset, load_dataset
from evals.ocr.report import SYNTHETIC_WARNING
from insurbank_ai.domain.invoice.confidence import CONFIDENCE_FIELDS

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
