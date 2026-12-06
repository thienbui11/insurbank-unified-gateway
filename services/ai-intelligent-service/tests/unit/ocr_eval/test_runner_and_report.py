"""Runner chịu được lỗi extractor; báo cáo luôn mở đầu bằng cảnh báo 6.4 và ghi đủ đầu báo cáo."""

import json
from datetime import UTC, datetime
from pathlib import Path

import pytest

from evals.datagen.build import DatasetSet, build
from evals.ocr.__main__ import main
from evals.ocr.dataset import EvalDataset, answers, load_dataset
from evals.ocr.report import SYNTHETIC_WARNING, build_report, render_markdown, report_to_dict, write_report
from evals.ocr.runner import run_sync
from insurbank_ai.infrastructure.fakes.fake_vision_extractor import FakeProfile, FakeVisionExtractor

NOW = datetime(2026, 12, 6, 1, 2, 3, tzinfo=UTC)


@pytest.fixture(scope="module")
def golden_dataset(tmp_path_factory: pytest.TempPathFactory) -> EvalDataset:
    out = tmp_path_factory.mktemp("golden")
    return load_dataset(build(DatasetSet.GOLDEN, out=out, render=False).directory)


def test_dataset_loads_manifest_and_answers(golden_dataset: EvalDataset) -> None:
    assert golden_dataset.set_name == "golden"
    assert len(golden_dataset.documents) == 12
    assert len(answers(golden_dataset)) == 12


def test_runner_records_extractor_error_and_keeps_going(golden_dataset: EvalDataset) -> None:
    table = answers(golden_dataset)
    first = golden_dataset.documents[0]
    del table[first.input_sha256]
    result = run_sync(golden_dataset, FakeVisionExtractor(table), "fake:PERFECT")

    assert len(result.outcomes) == 12
    assert result.outcomes[0].error is not None
    assert result.outcomes[0].error.startswith("UnknownImageError")
    assert all(o.error is None for o in result.outcomes[1:])


def test_report_starts_with_synthetic_warning_and_has_header(golden_dataset: EvalDataset) -> None:
    extractor = FakeVisionExtractor(answers(golden_dataset), FakeProfile.PERFECT)
    report = build_report(golden_dataset, run_sync(golden_dataset, extractor, extractor.extractor_id), NOW)

    markdown = render_markdown(report)
    assert markdown.startswith(f"> {SYNTHETIC_WARNING}\n")
    assert "fake:PERFECT" in markdown

    data = report_to_dict(report)
    assert data["warning"] == SYNTHETIC_WARNING
    assert data["report_schema_version"] == "1"
    assert data["dataset_version"] == "gen1-seed20261115"
    assert data["generated_at"] == "2026-12-06T01:02:03+00:00"
    assert data["documents"] == 12
    assert data["leaked_documents"] == []


def test_write_report_creates_json_and_markdown(golden_dataset: EvalDataset, tmp_path: Path) -> None:
    extractor = FakeVisionExtractor(answers(golden_dataset))
    report = build_report(golden_dataset, run_sync(golden_dataset, extractor, extractor.extractor_id), NOW)
    json_path, md_path = write_report(tmp_path / "r", report)
    assert json.loads(json_path.read_text(encoding="utf-8"))["extractor_id"] == "fake:PERFECT"
    assert md_path.read_text(encoding="utf-8").startswith("> ")


def test_cli_writes_report_under_dataset_without_colon_in_path(
    golden_dataset: EvalDataset, capsys: pytest.CaptureFixture[str]
) -> None:
    assert main(["run", "--dataset", str(golden_dataset.directory), "--extractor", "fake:DIGIT_SWAP"]) == 0
    assert (golden_dataset.directory / "reports" / "fake-DIGIT_SWAP" / "report.md").is_file()
    assert "12 tài liệu" in capsys.readouterr().out
