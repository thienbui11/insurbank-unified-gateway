"""Checkpoint của bộ chấm: chạy dài trên GPU thuê (Colab) bị ngắt thì chạy tiếp, không đo lại từ đầu."""

import json
from dataclasses import replace
from pathlib import Path

import pytest

from evals.datagen.build import DatasetSet, build
from evals.ocr.__main__ import main
from evals.ocr.dataset import EvalDataset, answers, load_dataset
from evals.ocr.runner import MAX_CONSECUTIVE_UNAVAILABLE, RunInterruptedError, run
from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.fakes.fake_vision_extractor import FakeVisionExtractor


@pytest.fixture(scope="module")
def golden_dataset(tmp_path_factory: pytest.TempPathFactory) -> EvalDataset:
    out = tmp_path_factory.mktemp("golden")
    return load_dataset(build(DatasetSet.GOLDEN, out=out, render=False).directory)


class _Scripted:
    """Bọc extractor giả: đếm lần gọi, ném lỗi ở tài liệu chỉ định, gắn model/prompt như extractor thật."""

    def __init__(
        self,
        dataset: EvalDataset,
        *,
        unavailable: frozenset[int] = frozenset(),
        unparseable: frozenset[int] = frozenset(),
        model: str = "qwen3-vl:8b-instruct",
        prompt_version: str = "v1",
    ) -> None:
        self._inner = FakeVisionExtractor(answers(dataset))
        self._index = {doc.input_path.read_bytes(): i for i, doc in enumerate(dataset.documents)}
        self._unavailable = unavailable
        self._unparseable = unparseable
        self._model = model
        self._prompt_version = prompt_version
        self.calls: list[int] = []

    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        i = self._index[image]
        self.calls.append(i)
        if i in self._unavailable:
            raise ExtractorUnavailable(UnavailableReason.TIMEOUT, "hết giờ")
        if i in self._unparseable:
            error = ExtractionUnparseable("không phải JSON", "lặp lặp lặp")
            error.attach_extractor("ollama", self._model, self._prompt_version, "sha")
            raise error
        result = await self._inner.extract(image, invoice_type)
        return replace(
            result, model_version=self._model, prompt_version=self._prompt_version, model_digest="sha"
        )


def _rows(path: Path) -> list[dict[str, object]]:
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]


async def test_checkpoint_gets_one_row_per_document_as_it_runs(
    golden_dataset: EvalDataset, tmp_path: Path
) -> None:
    checkpoint = tmp_path / "extractions.partial.jsonl"
    extractor = _Scripted(golden_dataset, unparseable=frozenset({4}))

    result = await run(golden_dataset, extractor, "ollama", checkpoint=checkpoint)

    rows = _rows(checkpoint)
    assert [r["doc_id"] for r in rows] == [d.doc_id for d in golden_dataset.documents]
    assert rows[0]["model"] == "qwen3-vl:8b-instruct"
    assert rows[0]["prompt_version"] == "v1"
    assert rows[0]["model_digest"] == "sha"
    assert rows[4]["extraction"] is None
    assert rows[4]["raw_output"] == "lặp lặp lặp"
    assert str(rows[4]["error"]).startswith("ExtractionUnparseable")
    assert len(result.outcomes) == 12


async def test_unparseable_documents_keep_model_and_prompt_even_when_every_document_fails(
    golden_dataset: EvalDataset, tmp_path: Path
) -> None:
    # R3 lần 1: golden lỗi 12/12 và báo cáo ghi "Model: -", không biết prompt nào đã hỏng.
    checkpoint = tmp_path / "extractions.partial.jsonl"
    every = frozenset(range(len(golden_dataset.documents)))

    result = await run(
        golden_dataset, _Scripted(golden_dataset, unparseable=every), "ollama", checkpoint=checkpoint
    )

    expected = ("qwen3-vl:8b-instruct", "v1", "sha")
    assert (result.model_version, result.prompt_version, result.model_digest) == expected
    assert {(r["model"], r["prompt_version"], r["model_digest"]) for r in _rows(checkpoint)} == {expected}


async def test_resume_skips_checkpointed_documents_and_matches_uninterrupted_run(
    golden_dataset: EvalDataset, tmp_path: Path
) -> None:
    checkpoint = tmp_path / "extractions.partial.jsonl"
    first_five = replace(golden_dataset, documents=golden_dataset.documents[:5])
    await run(
        first_five, _Scripted(golden_dataset, unparseable=frozenset({2})), "ollama", checkpoint=checkpoint
    )

    second = _Scripted(golden_dataset, unparseable=frozenset({2}))
    resumed = await run(golden_dataset, second, "ollama", checkpoint=checkpoint, resume=True)
    straight = await run(golden_dataset, _Scripted(golden_dataset, unparseable=frozenset({2})), "ollama")

    assert second.calls == list(range(5, 12))
    assert len(_rows(checkpoint)) == 12
    for got, want in zip(resumed.outcomes, straight.outcomes, strict=True):
        assert got.document.doc_id == want.document.doc_id
        assert got.extraction == want.extraction
        assert got.findings == want.findings
        assert got.error == want.error
        assert got.raw_output == want.raw_output
    assert (resumed.model_version, resumed.prompt_version, resumed.model_digest) == (
        "qwen3-vl:8b-instruct",
        "v1",
        "sha",
    )


async def test_existing_checkpoint_without_resume_is_refused(
    golden_dataset: EvalDataset, tmp_path: Path
) -> None:
    checkpoint = tmp_path / "extractions.partial.jsonl"
    one = replace(golden_dataset, documents=golden_dataset.documents[:1])
    await run(one, _Scripted(golden_dataset), "ollama", checkpoint=checkpoint)

    with pytest.raises(FileExistsError):
        await run(one, _Scripted(golden_dataset), "ollama", checkpoint=checkpoint)


async def test_resume_rejects_checkpoint_from_another_prompt(
    golden_dataset: EvalDataset, tmp_path: Path
) -> None:
    checkpoint = tmp_path / "extractions.partial.jsonl"
    two = replace(golden_dataset, documents=golden_dataset.documents[:2])
    await run(two, _Scripted(golden_dataset, prompt_version="v1"), "ollama", checkpoint=checkpoint)

    with pytest.raises(ValueError, match="prompt_version"):
        await run(
            golden_dataset,
            _Scripted(golden_dataset, prompt_version="v2"),
            "ollama",
            checkpoint=checkpoint,
            resume=True,
        )


async def test_resume_rejects_doc_ids_not_in_dataset(golden_dataset: EvalDataset, tmp_path: Path) -> None:
    checkpoint = tmp_path / "extractions.partial.jsonl"
    checkpoint.write_text(
        json.dumps({"doc_id": "cal-9999", "extraction": None, "error": "x", "raw_output": None}) + "\n",
        encoding="utf-8",
    )

    with pytest.raises(ValueError, match="cal-9999"):
        await run(golden_dataset, _Scripted(golden_dataset), "ollama", checkpoint=checkpoint, resume=True)


async def test_resume_drops_a_half_written_last_line(golden_dataset: EvalDataset, tmp_path: Path) -> None:
    checkpoint = tmp_path / "extractions.partial.jsonl"
    three = replace(golden_dataset, documents=golden_dataset.documents[:3])
    await run(three, _Scripted(golden_dataset), "ollama", checkpoint=checkpoint)
    with checkpoint.open("a", encoding="utf-8") as f:
        f.write('{"doc_id": "golden-')  # tiến trình chết giữa lúc ghi

    second = _Scripted(golden_dataset)
    result = await run(golden_dataset, second, "ollama", checkpoint=checkpoint, resume=True)

    assert second.calls == list(range(3, 12))
    assert [r["doc_id"] for r in _rows(checkpoint)] == [d.doc_id for d in golden_dataset.documents]
    assert all(o.error is None for o in result.outcomes)


async def test_consecutive_unavailable_stops_run_and_leaves_documents_for_resume(
    golden_dataset: EvalDataset, tmp_path: Path
) -> None:
    checkpoint = tmp_path / "extractions.partial.jsonl"
    dead_from_two = frozenset(range(2, 12))

    with pytest.raises(RunInterruptedError):
        await run(
            golden_dataset,
            _Scripted(golden_dataset, unavailable=dead_from_two),
            "ollama",
            checkpoint=checkpoint,
        )

    assert [r["doc_id"] for r in _rows(checkpoint)] == [d.doc_id for d in golden_dataset.documents[:2]]
    second = _Scripted(golden_dataset)
    result = await run(golden_dataset, second, "ollama", checkpoint=checkpoint, resume=True)
    assert second.calls == list(range(2, 12))
    assert all(o.error is None for o in result.outcomes)


async def test_isolated_unavailable_is_recorded_and_not_retried_on_resume(
    golden_dataset: EvalDataset, tmp_path: Path
) -> None:
    checkpoint = tmp_path / "extractions.partial.jsonl"
    flaky = frozenset({3, 7, 8}) if MAX_CONSECUTIVE_UNAVAILABLE > 2 else frozenset({3})

    result = await run(
        golden_dataset, _Scripted(golden_dataset, unavailable=flaky), "ollama", checkpoint=checkpoint
    )

    assert [i for i, o in enumerate(result.outcomes) if o.error] == sorted(flaky)
    assert len(_rows(checkpoint)) == 12
    again = _Scripted(golden_dataset)
    await run(golden_dataset, again, "ollama", checkpoint=checkpoint, resume=True)
    assert again.calls == []


async def test_without_checkpoint_unavailable_documents_are_recorded_and_run_continues(
    golden_dataset: EvalDataset,
) -> None:
    result = await run(
        golden_dataset, _Scripted(golden_dataset, unavailable=frozenset(range(2, 12))), "ollama"
    )
    assert len(result.outcomes) == 12
    assert sum(o.error is not None for o in result.outcomes) == 10


def test_cli_removes_checkpoint_after_report_and_refuses_stale_one(
    golden_dataset: EvalDataset, tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    out = tmp_path / "reports"
    args = [
        "run",
        "--dataset",
        str(golden_dataset.directory),
        "--extractor",
        "fake:PERFECT",
        "--out",
        str(out),
    ]

    assert main(args) == 0
    assert (out / "extractions.jsonl").is_file()
    assert not (out / "extractions.partial.jsonl").exists()

    (out / "extractions.partial.jsonl").write_text("", encoding="utf-8")
    assert main(args) == 1
    assert "--resume" in capsys.readouterr().err
    assert main([*args, "--resume"]) == 0
    assert not (out / "extractions.partial.jsonl").exists()
