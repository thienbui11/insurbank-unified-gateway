"""Runner chịu được lỗi extractor; báo cáo luôn mở đầu bằng cảnh báo 6.4 và ghi đủ đầu báo cáo."""

import json
from dataclasses import replace
from datetime import UTC, datetime
from pathlib import Path

import pytest

from evals.datagen.build import DatasetSet, build
from evals.ocr.__main__ import main
from evals.ocr.dataset import EvalDataset, answers, load_dataset
from evals.ocr.report import SYNTHETIC_WARNING, build_report, render_markdown, report_to_dict, write_report
from evals.ocr.runner import run, run_sync
from insurbank_ai.application.ocr.codec import invoice_from_dict
from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.domain.invoice.extraction import InvoiceType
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


class _FlakyExtractor:
    """Ném RATE_LIMITED `failures` lần ở mỗi tài liệu rồi trả kết quả của extractor thật bên dưới."""

    def __init__(self, inner: FakeVisionExtractor, failures: int) -> None:
        self._inner = inner
        self._failures = failures
        self._seen: dict[bytes, int] = {}

    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        count = self._seen.get(image, 0)
        self._seen[image] = count + 1
        if count < self._failures:
            raise ExtractorUnavailable(UnavailableReason.RATE_LIMITED, "429")
        return await self._inner.extract(image, invoice_type)


async def test_rate_limited_document_is_retried_then_recorded(
    golden_dataset: EvalDataset, monkeypatch: pytest.MonkeyPatch
) -> None:
    sleeps: list[float] = []

    async def fake_sleep(seconds: float) -> None:
        sleeps.append(seconds)

    monkeypatch.setattr("evals.ocr.runner.asyncio.sleep", fake_sleep)
    inner = FakeVisionExtractor(answers(golden_dataset))
    one_doc = replace(golden_dataset, documents=golden_dataset.documents[:1])

    recovered = await run(one_doc, _FlakyExtractor(inner, 2), "flaky", rate_limit_retries=2)
    assert recovered.outcomes[0].error is None
    assert sleeps == [30, 60]

    sleeps.clear()
    exhausted = await run(one_doc, _FlakyExtractor(inner, 2), "flaky", rate_limit_retries=1)
    assert exhausted.outcomes[0].extraction is None
    assert (exhausted.outcomes[0].error or "").startswith("ExtractorUnavailable")
    assert sleeps == [30]

    sleeps.clear()
    default = await run(one_doc, _FlakyExtractor(inner, 1), "flaky")
    assert default.outcomes[0].error is not None
    assert sleeps == []


async def test_unparseable_output_keeps_raw_output(golden_dataset: EvalDataset) -> None:
    golden_dataset_one = replace(golden_dataset, documents=golden_dataset.documents[:1])

    class Garbled:
        async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
            raise ExtractionUnparseable("không phải JSON", "xin chào")

    result = await run(golden_dataset_one, Garbled(), "garbled")
    assert result.outcomes[0].raw_output == "xin chào"
    assert (result.outcomes[0].error or "").startswith("ExtractionUnparseable")


def test_extractions_jsonl_round_trips(golden_dataset: EvalDataset, tmp_path: Path) -> None:
    table = answers(golden_dataset)
    del table[golden_dataset.documents[0].input_sha256]
    result = run_sync(golden_dataset, FakeVisionExtractor(table), "fake:PERFECT")
    report = build_report(golden_dataset, result, NOW)
    write_report(tmp_path, report, result)

    rows = [json.loads(line) for line in (tmp_path / "extractions.jsonl").read_text("utf-8").splitlines()]
    assert [r["doc_id"] for r in rows] == [d.doc_id for d in golden_dataset.documents]
    assert rows[0]["extraction"] is None
    assert rows[0]["error"].startswith("UnknownImageError")
    for row, outcome in zip(rows[1:], result.outcomes[1:], strict=True):
        assert outcome.extraction is not None
        assert invoice_from_dict(row["extraction"]) == outcome.extraction
        assert row["raw_output"] == outcome.raw_output
        assert row["model"] == result.model_version
        assert row["prompt_version"] == result.prompt_version
        assert "model_digest" in row
