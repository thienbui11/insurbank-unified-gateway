"""Chỉ số truy xuất. Câu có `expected_clause_ids` rỗng (bẫy phiên bản) không tính vào ba chỉ số xếp hạng:
chúng được báo riêng (`summarize`), vì không có "đáp án đúng" để xếp hạng."""

from collections.abc import Sequence
from dataclasses import dataclass


def hit_at_1(ranked: Sequence[str], expected: Sequence[str]) -> bool:
    return bool(ranked) and ranked[0] in expected


def recall_at_k(ranked: Sequence[str], expected: Sequence[str], k: int) -> float:
    """Tỷ lệ điều khoản đúng nằm trong top k. Gọi với `expected` không rỗng."""
    if not expected:
        raise ValueError("expected rỗng: không tính recall")
    return len(set(ranked[:k]) & set(expected)) / len(set(expected))


def reciprocal_rank(ranked: Sequence[str], expected: Sequence[str], k: int = 10) -> float:
    """1 / vị trí (từ 1) của điều khoản đúng đầu tiên trong top k; 0 nếu không có."""
    for position, clause_id in enumerate(ranked[:k], start=1):
        if clause_id in expected:
            return 1 / position
    return 0.0


@dataclass(frozen=True)
class QuestionResult:
    question_id: str
    category: str
    expected: tuple[str, ...]
    ranked: tuple[str, ...]


@dataclass(frozen=True)
class Summary:
    answerable: int
    hit_at_1: float
    recall_at_3: float
    mrr_at_10: float
    trap_questions: int
    trap_returned_nothing: int
    trap_returned_something: int


def summarize(results: Sequence[QuestionResult]) -> Summary:
    answerable = [r for r in results if r.expected]
    traps = [r for r in results if not r.expected]
    n = len(answerable)

    def mean(values: list[float]) -> float:
        return sum(values) / len(values) if values else 0.0

    return Summary(
        answerable=n,
        hit_at_1=mean([float(hit_at_1(r.ranked, r.expected)) for r in answerable]),
        recall_at_3=mean([recall_at_k(r.ranked, r.expected, 3) for r in answerable]),
        mrr_at_10=mean([reciprocal_rank(r.ranked, r.expected, 10) for r in answerable]),
        trap_questions=len(traps),
        trap_returned_nothing=sum(1 for r in traps if not r.ranked),
        trap_returned_something=sum(1 for r in traps if r.ranked),
    )
