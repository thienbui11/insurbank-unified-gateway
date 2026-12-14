"""Kiểm tra bộ nạp prompt và nội dung prompt OCR đang active (thiết kế OCR, mục 5.4)."""

from pathlib import Path

import pytest

from insurbank_ai.infrastructure.llm.invoice_schema import FREE_TEXT_NOTES_MAX_CHARS, response_json_schema
from insurbank_ai.infrastructure.llm.prompts import load_prompt

PROMPTS_DIR = Path(__file__).resolve().parents[4] / "prompts"


def _write(directory: Path, filename: str, status: str, body: str) -> None:
    (directory / filename).write_text(f"---\nversion: x\nstatus: {status}\n---\n\n{body}\n", encoding="utf-8")


def test_loads_active_v2_and_reads_version() -> None:
    prompt = load_prompt(PROMPTS_DIR)

    assert prompt.version == "v2"
    assert prompt.name == "ocr_invoice"
    assert not prompt.text.startswith("---")


def test_prompt_covers_spike_rules() -> None:
    text = load_prompt(PROMPTS_DIR).text

    for phrase in ("null", "Ký hiệu", "Số", "nguyên văn", "plate_number", "free_text_notes"):
        assert phrase in text


def test_prompt_names_every_schema_field_because_ollama_never_shows_the_schema_to_the_model() -> None:
    # Ollama dùng schema để chặn token, không đưa vào ngữ cảnh: model chỉ biết trường qua prompt.
    text = load_prompt(PROMPTS_DIR).text
    schema = response_json_schema()
    names = set(schema["properties"]) | set(schema["$defs"]["_LineItemModel"]["properties"])

    assert sorted(name for name in names if f"`{name}`" not in text) == []


def test_prompt_states_the_same_free_text_notes_cap_as_the_schema() -> None:
    text = load_prompt(PROMPTS_DIR).text

    assert f"{FREE_TEXT_NOTES_MAX_CHARS} ký tự" in text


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
