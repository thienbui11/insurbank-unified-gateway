"""Dựng token cho OR-tsquery: hư từ, mã điều khoản, trùng, và token không mang cú pháp tsquery."""

from insurbank_ai.infrastructure.vectorstore.lexical_retriever import STOP_SYLLABLES, query_tokens


def test_drops_stop_syllables_and_duplicates() -> None:
    assert query_tokens("Thực phẩm chức năng có được bồi thường không? Bồi thường") == [
        "thuc", "pham", "chuc", "nang", "boi", "thuong",
    ]  # fmt: skip


def test_unaccented_and_accented_queries_give_same_tokens() -> None:
    assert query_tokens("phẫu thuật thẩm mỹ") == query_tokens("phau thuat tham my")


def test_clause_codes_are_not_part_of_the_text_query() -> None:
    assert query_tokens("điều SK-4.2 quy định gì") == ["dieu", "quy", "dinh"]


def test_tokens_cannot_carry_tsquery_syntax() -> None:
    tokens = query_tokens("a' | !b & (c) <-> d:* ; DROP TABLE policy_chunks;--")

    assert all(t.isascii() and t.isalnum() for t in tokens)


def test_stop_list_is_small_and_contains_the_design_examples() -> None:
    assert {"co", "duoc", "khong", "cua"} <= STOP_SYLLABLES
    assert len(STOP_SYLLABLES) <= 35
