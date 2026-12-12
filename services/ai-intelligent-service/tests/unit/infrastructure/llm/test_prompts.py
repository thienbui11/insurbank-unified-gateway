"""Kiểm tra bộ nạp prompt và nội dung `ocr_invoice.v1.md` (thiết kế OCR, mục 5.4)."""

from pathlib import Path

import pytest

from insurbank_ai.infrastructure.llm.prompts import load_prompt

PROMPTS_DIR = Path(__file__).resolve().parents[4] / "prompts"


def _write(directory: Path, filename: str, status: str, body: str) -> None:
    (directory / filename).write_text(f"---\nversion: x\nstatus: {status}\n---\n\n{body}\n", encoding="utf-8")


def test_loads_active_v1_and_reads_version() -> None:
    prompt = load_prompt(PROMPTS_DIR)

    assert prompt.version == "v1"
    assert prompt.name == "ocr_invoice"
    assert not prompt.text.startswith("---")


def test_prompt_covers_spike_rules() -> None:
    text = load_prompt(PROMPTS_DIR).text

    for phrase in ("null", "Ký hiệu", "Số", "nguyên văn", "plate_number", "free_text_notes"):
        assert phrase in text


def test_picks_highest_active_version_and_skips_drafts(tmp_path: Path) -> None:
    _write(tmp_path, "ocr_invoice.v1.md", "active", "một")
    _write(tmp_path, "ocr_invoice.v2.md", "active", "hai")
    _write(tmp_path, "ocr_invoice.v10.md", "draft", "mười")
    _write(tmp_path, "other.v9.md", "active", "khác")

    prompt = load_prompt(tmp_path)

    assert prompt.version == "v2"
    assert prompt.text == "hai"


def test_raises_when_no_active_prompt(tmp_path: Path) -> None:
    _write(tmp_path, "ocr_invoice.v1.md", "draft", "nháp")

    with pytest.raises(LookupError, match="active"):
        load_prompt(tmp_path)
