"""Chỉ số truy xuất tính trên dữ liệu làm tay."""

import json
from pathlib import Path

import pytest

from evals.rag.metrics import QuestionResult, hit_at_1, recall_at_k, reciprocal_rank, summarize
from evals.rag.runner import DEFAULT_QUESTIONS, load_questions


def test_hit_at_1() -> None:
    assert hit_at_1(["A", "B"], ["A"])
    assert not hit_at_1(["B", "A"], ["A"])
    assert not hit_at_1([], ["A"])


def test_recall_at_k_counts_expected_found_in_top_k() -> None:
    assert recall_at_k(["A", "X", "B", "C"], ["A", "B"], 3) == 1.0
    assert recall_at_k(["A", "X", "Y", "B"], ["A", "B"], 3) == 0.5
    assert recall_at_k(["X"], ["A"], 3) == 0.0


def test_recall_at_k_rejects_empty_expected() -> None:
    with pytest.raises(ValueError, match="rỗng"):
        recall_at_k(["A"], [], 3)


def test_reciprocal_rank_uses_first_expected_hit_within_k() -> None:
    assert reciprocal_rank(["A"], ["A"]) == 1.0
    assert reciprocal_rank(["X", "Y", "B", "A"], ["A", "B"]) == pytest.approx(1 / 3)
    assert reciprocal_rank(["X"] * 10 + ["A"], ["A"], k=10) == 0.0
    assert reciprocal_rank([], ["A"]) == 0.0


def test_summarize_averages_answerable_and_reports_traps_separately() -> None:
    results = [
        QuestionResult("1", "c", ("A",), ("A", "B")),  # hit, recall 1, rr 1
        QuestionResult("2", "c", ("A",), ("B", "A")),  # miss@1, recall 1, rr 0.5
        QuestionResult("3", "c", ("A", "B"), ("X", "Y", "Z", "A")),  # recall@3 0, rr 0.25
        QuestionResult("4", "t", (), ()),  # bẫy: rỗng
        QuestionResult("5", "t", (), ("A",)),  # bẫy: có kết quả
        QuestionResult("6", "t", (), ("A", "B")),
    ]

    s = summarize(results)

    assert s.answerable == 3
    assert s.hit_at_1 == pytest.approx(1 / 3)
    assert s.recall_at_3 == pytest.approx((1 + 1 + 0) / 3)
    assert s.mrr_at_10 == pytest.approx((1 + 0.5 + 0.25) / 3)
    assert (s.trap_questions, s.trap_returned_nothing, s.trap_returned_something) == (3, 1, 2)


def test_summarize_of_nothing_is_zero_not_error() -> None:
    s = summarize([])

    assert (s.answerable, s.hit_at_1, s.mrr_at_10) == (0, 0.0, 0.0)


def test_question_file_matches_design_composition() -> None:
    questions = load_questions(DEFAULT_QUESTIONS)

    assert len(questions) == 40
    assert len({q.id for q in questions}) == 40
    categories = {q.category for q in questions}
    assert categories == {
        "paraphrase", "unaccented", "exclusion", "explicit_code", "cross_clause", "version_trap",
    }  # fmt: skip
    assert all(not q.expected_clause_ids for q in questions if q.category == "version_trap")
    assert all(q.expected_clause_ids for q in questions if q.category != "version_trap")


def test_expected_clauses_exist_in_the_questioned_version() -> None:
    """Đáp án kỳ vọng phải là điều khoản có thật của đúng phiên bản được hỏi."""
    from insurbank_ai.domain.policy.clause import parse_clauses

    rules = Path(__file__).resolve().parents[5] / "mock-data" / "policy-rules"
    known = {
        (c.product_version, c.clause_id)
        for f in rules.glob("*.md")
        for c in parse_clauses(f.read_text(encoding="utf-8"))
    }
    raw = json.loads(DEFAULT_QUESTIONS.read_text(encoding="utf-8"))["questions"]

    for q in raw:
        for clause_id in q["expected_clause_ids"]:
            assert (q["product_version"], clause_id) in known, q["id"]
