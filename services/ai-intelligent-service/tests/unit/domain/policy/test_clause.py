"""Bộ đọc điều khoản Markdown và chuẩn hóa văn bản (thiết kế tuần 7, mục 5.2)."""

from datetime import date
from pathlib import Path

import pytest

from insurbank_ai.domain.policy.clause import (
    ClauseParseError,
    extract_clause_codes,
    normalize_text,
    parse_clauses,
    tokenize,
)

RULES_DIR = Path(__file__).resolve().parents[6] / "mock-data" / "policy-rules"

FRONT = "---\nproduct: HEALTH_GOLD\nversion: SK-2026.1\neffective_from: 2026-01-01\n---\n"


def test_parses_clauses_with_front_matter_fields() -> None:
    md = (
        FRONT
        + "\n## Chương 3\n\n### SK-3.1 Thời gian chờ\n\nDòng một.\n\n- gạch đầu dòng\n\n"
        + "### SK-4.1 Nội trú\n\nHạn mức.\n"
    )

    clauses = parse_clauses(md)

    assert [c.clause_id for c in clauses] == ["SK-3.1", "SK-4.1"]
    first = clauses[0]
    assert first.product == "HEALTH_GOLD"
    assert first.product_version == "SK-2026.1"
    assert first.title == "Thời gian chờ"
    assert first.effective_from == date(2026, 1, 1)
    assert first.text == "Dòng một.\n\n- gạch đầu dòng"


def test_utf8_bom_before_front_matter_is_ignored() -> None:
    """Notepad trên Windows lưu UTF-8 kèm BOM; front matter vẫn phải được nhận ra."""
    md = "﻿" + FRONT + "### SK-3.1 A\n\nNội dung A.\n"

    assert [c.clause_id for c in parse_clauses(md)] == ["SK-3.1"]


def test_clause_body_stops_at_chapter_heading() -> None:
    md = FRONT + "### SK-3.1 A\n\nNội dung A.\n\n## Chương 4\n\n### SK-4.1 B\n\nNội dung B.\n"

    assert [c.text for c in parse_clauses(md)] == ["Nội dung A.", "Nội dung B."]


def test_parses_real_rule_files() -> None:
    # Thiết kế ghi 11 + 8 = 19 điều khoản nhưng file thật có 10 + 8 = 18 (đếm trực tiếp).

    sk = parse_clauses((RULES_DIR / "SK-2026.1.md").read_text(encoding="utf-8"))
    xe = parse_clauses((RULES_DIR / "XE-2026.1.md").read_text(encoding="utf-8"))

    assert (len(sk), len(xe)) == (10, 8)
    assert {c.product_version for c in sk} == {"SK-2026.1"}
    assert all(c.text for c in sk + xe)


def test_content_hash_depends_on_title_and_text() -> None:
    a = parse_clauses(FRONT + "### SK-3.1 A\n\nNội dung.\n")[0]
    same = parse_clauses(FRONT + "### SK-3.1 A\n\nNội dung.\n")[0]
    other_text = parse_clauses(FRONT + "### SK-3.1 A\n\nNội dung khác.\n")[0]
    other_title = parse_clauses(FRONT + "### SK-3.1 B\n\nNội dung.\n")[0]

    assert len(a.content_hash) == 64
    assert a.content_hash == same.content_hash
    assert len({a.content_hash, other_text.content_hash, other_title.content_hash}) == 3


def test_rejects_duplicate_clause_code() -> None:
    md = FRONT + "### SK-3.1 A\n\nx\n\n### SK-3.1 B\n\ny\n"

    with pytest.raises(ClauseParseError, match=r"SK-3\.1"):
        parse_clauses(md)


def test_rejects_missing_front_matter() -> None:
    with pytest.raises(ClauseParseError, match=r"(?i)front matter"):
        parse_clauses("### SK-3.1 A\n\nx\n")


def test_rejects_unterminated_front_matter() -> None:
    with pytest.raises(ClauseParseError, match=r"(?i)front matter"):
        parse_clauses("---\nproduct: X\nversion: SK-2026.1\n### SK-3.1 A\n")


@pytest.mark.parametrize("missing", ["product", "version", "effective_from"])
def test_rejects_front_matter_without_required_key(missing: str) -> None:
    lines = [ln for ln in FRONT.splitlines() if not ln.startswith(missing)]
    md = "\n".join(lines) + "\n### SK-3.1 A\n\nx\n"

    with pytest.raises(ClauseParseError, match=missing):
        parse_clauses(md)


def test_rejects_invalid_effective_from() -> None:
    md = FRONT.replace("2026-01-01", "01/01/2026") + "### SK-3.1 A\n\nx\n"

    with pytest.raises(ClauseParseError, match="effective_from"):
        parse_clauses(md)


@pytest.mark.parametrize(
    "heading", ["### SK3.1 A", "### AB-3.1 A", "### SK-3 A", "### sk-3.1 A", "### Ghi chú"]
)
def test_rejects_malformed_clause_code(heading: str) -> None:
    with pytest.raises(ClauseParseError, match="mã điều khoản"):
        parse_clauses(FRONT + f"{heading}\n\nx\n")


def test_rejects_clause_with_other_product_prefix() -> None:
    with pytest.raises(ClauseParseError, match=r"XE-2\.1"):
        parse_clauses(FRONT + "### XE-2.1 Phạm vi\n\nx\n")


def test_rejects_file_without_clauses() -> None:
    with pytest.raises(ClauseParseError, match="không có điều khoản"):
        parse_clauses(FRONT + "# Tiêu đề\n")


def test_rejects_clause_without_title_or_body() -> None:
    with pytest.raises(ClauseParseError, match=r"SK-3\.1"):
        parse_clauses(FRONT + "### SK-3.1\n\nx\n")
    with pytest.raises(ClauseParseError, match=r"SK-3\.1"):
        parse_clauses(FRONT + "### SK-3.1 A\n\n### SK-4.1 B\n\ny\n")


def test_normalize_text_strips_diacritics_and_lowercases() -> None:
    assert normalize_text("Thực phẩm chức năng") == "thuc pham chuc nang"
    assert normalize_text("Đồng chi trả, ĐẶT") == "dong chi tra, dat"


def test_normalize_text_handles_decomposed_input() -> None:
    decomposed = "Họp đồng"  # NFD

    assert normalize_text(decomposed) == "hop dong"


def test_tokenize_splits_into_ascii_tokens_and_drops_zero_runs() -> None:
    assert tokenize("Tối đa 100.000.000 đồng, SK-5.1!") == ["toi", "da", "100", "dong", "sk", "5", "1"]


def test_extract_clause_codes_finds_codes_in_order_without_duplicates() -> None:
    assert extract_clause_codes("so sánh sk-5.1 với XE-3.1 và SK-5.1") == ["SK-5.1", "XE-3.1"]
    assert extract_clause_codes("không có mã, SK5.1 hay SK-5 cũng không") == []
