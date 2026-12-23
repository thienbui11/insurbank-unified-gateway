"""`build(render=False)`: dựng bộ dữ liệu không cần trình duyệt, đủ file và manifest đúng hash."""

import hashlib
import json
from decimal import Decimal
from pathlib import Path

import pytest

from evals.datagen import golden
from evals.datagen.build import MANIFEST, DatasetSet, build
from insurbank_ai.domain.invoice.validation import validate


def _manifest(directory: Path) -> list[dict[str, object]]:
    return [json.loads(line) for line in (directory / MANIFEST).read_text(encoding="utf-8").splitlines()]


def test_golden_build_without_render_writes_dataset(tmp_path: Path) -> None:
    result = build(DatasetSet.GOLDEN, out=tmp_path, render=False)

    assert result.documents == 12
    assert result.directory == tmp_path / result.dataset_version / "golden"
    rows = _manifest(result.directory)
    assert [row["case_id"] for row in rows][:3] == ["H1", "H2", "H3"]
    for row in rows:
        html = (result.directory / str(row["html"])).read_bytes()
        assert row["input"] == "html"
        assert row["png"] is None
        assert row["input_sha256"] == hashlib.sha256(html).hexdigest()
        assert row["data_class"] == "SYNTHETIC"
        assert (result.directory / str(row["spec"])).is_file()
    assert (result.directory / "fonts" / "BeVietnamPro-Regular.ttf").is_file()
    assert not (result.directory / "png").exists()

    dataset = json.loads((result.directory / "dataset.json").read_text(encoding="utf-8"))
    assert dataset["rendered"] is False
    assert dataset["documents"] == 12
    registry = json.loads((result.directory / "einvoice_registry.json").read_text(encoding="utf-8"))
    assert len(registry["entries"]) == 11


def test_h4_manifest_row_carries_labels(tmp_path: Path) -> None:
    result = build(DatasetSet.GOLDEN, out=tmp_path, render=False)
    h4 = next(row for row in _manifest(result.directory) if row["case_id"] == "H4")
    assert h4["tampering"] == ["TOTAL_OVERWRITE"]
    assert h4["expected_findings"] == ["TOTAL_MISMATCH", "AMOUNT_WORDS_DIGITS_MISMATCH"]


def test_demo_build_has_demo_cases_and_second_e2_invoice(tmp_path: Path) -> None:
    result = build(DatasetSet.DEMO, out=tmp_path, render=False)

    assert result.directory == tmp_path / result.dataset_version / "demo"
    rows = _manifest(result.directory)
    assert [row["case_id"] for row in rows] == ["H1", "H4", "H5", "M4", "E3", "E2", "E2B"]
    assert rows[-1]["doc_id"] == "golden-E2B"
    registry = json.loads((result.directory / "einvoice_registry.json").read_text(encoding="utf-8"))
    assert len(registry["entries"]) == 7


def test_e2b_is_another_clean_invoice_of_the_same_hospital() -> None:
    specs = {spec.labels.case_id: spec.invoice for spec in golden.build_demo_specs()}

    # Lớn hơn 8 triệu hạn mức còn lại: hồ sơ nào được duyệt trước cũng dùng hết hạn mức.
    assert specs["E2B"].total_amount == Decimal(9_000_000)
    assert specs["E2B"].seller_tax_code == specs["E2"].seller_tax_code == "0319000273"
    assert specs["E2B"].invoice_no != specs["E2"].invoice_no
    assert validate(specs["E2B"]) == ()


def test_rebuild_is_byte_identical(tmp_path: Path) -> None:
    first = build(DatasetSet.CALIBRATION, seed=11, count=20, out=tmp_path, render=False)
    manifest = (first.directory / MANIFEST).read_bytes()
    second = build(DatasetSet.CALIBRATION, seed=11, count=20, out=tmp_path, render=False)
    assert (second.directory / MANIFEST).read_bytes() == manifest
    assert len(_manifest(second.directory)) == 20


def test_should_refuse_to_wipe_a_directory_that_is_not_a_dataset(tmp_path: Path) -> None:
    target = tmp_path / "gen1-seed20261115" / "golden"
    target.mkdir(parents=True)
    (target / "notes.txt").write_text("đừng xóa", encoding="utf-8")

    with pytest.raises(FileExistsError):
        build(DatasetSet.GOLDEN, out=tmp_path, render=False)
    assert (target / "notes.txt").read_text(encoding="utf-8") == "đừng xóa"


def test_cli_builds_without_render(tmp_path: Path, capsys: pytest.CaptureFixture[str]) -> None:
    from evals.datagen.__main__ import main

    assert main(["build", "--set", "golden", "--no-render", "--out", str(tmp_path)]) == 0
    assert "12 hóa đơn" in capsys.readouterr().out
