"""Trộn RRF và bộ tra cứu lai (thiết kế tuần 8, mục 13), với hai bộ tra cứu giả trong bộ nhớ."""

import logging
from collections.abc import Sequence
from datetime import date

import pytest

from insurbank_ai.application.policy.hybrid_retrieval import HybridClauseRetriever, rrf_fuse
from insurbank_ai.application.ports.clauses import RetrievalMethod, RetrievedClause
from insurbank_ai.application.ports.embeddings import EmbeddingUnavailableError
from insurbank_ai.domain.policy.clause import Clause

VERSION = "SK-2026.1"


def _clause(code: str) -> Clause:
    return Clause(
        product="SK",
        product_version=VERSION,
        clause_id=code,
        title=f"Điều {code}",
        text=f"Nội dung {code}",
        effective_from=date(2026, 1, 1),
    )


class _Ranked:
    """Bộ tra cứu giả trả danh sách cố định; ghi lại `limit` được hỏi."""

    def __init__(self, ranked: Sequence[tuple[str, RetrievalMethod]], error: Exception | None = None) -> None:
        self._ranked = ranked
        self._error = error
        self.limits: list[int] = []
        self.fetched: list[tuple[str, tuple[str, ...]]] = []

    async def retrieve(self, product_version: str, query: str, limit: int = 5) -> list[RetrievedClause]:
        self.limits.append(limit)
        if self._error is not None:
            raise self._error
        return [RetrievedClause(_clause(c), 1.0, m) for c, m in self._ranked][:limit]

    async def fetch(self, product_version: str, clause_ids: Sequence[str]) -> list[Clause]:
        self.fetched.append((product_version, tuple(clause_ids)))
        return [_clause(c) for c in clause_ids]


FT = RetrievalMethod.FULL_TEXT
VEC = RetrievalMethod.VECTOR


def _ids(found: list[RetrievedClause]) -> list[str]:
    return [r.clause.clause_id for r in found]


# --- rrf_fuse -------------------------------------------------------------------------------------


def test_rrf_scores_are_sum_of_reciprocal_ranks() -> None:
    fused = dict(rrf_fuse([["A", "B"], ["B", "C"]], k=60))

    assert fused["A"] == pytest.approx(1 / 61)
    assert fused["B"] == pytest.approx(1 / 62 + 1 / 61)
    assert fused["C"] == pytest.approx(1 / 62)


def test_rrf_ranks_item_found_by_both_lists_above_item_found_by_one() -> None:
    assert [c for c, _ in rrf_fuse([["A", "B"], ["B", "C"]])] == ["B", "A", "C"]


def test_rrf_tie_prefers_better_single_rank_then_earlier_list() -> None:
    # A và X đều chỉ có hạng 1 ở một danh sách: điểm bằng nhau, danh sách đầu (từ vựng) thắng.
    # C (hạng 2) đứng sau mọi mục hạng 1 có cùng điểm hay không.
    assert [c for c, _ in rrf_fuse([["A", "C"], ["X"]])] == ["A", "X", "C"]


def test_rrf_counts_duplicates_within_one_list_once_at_best_rank() -> None:
    fused = dict(rrf_fuse([["A", "A", "B"]], k=60))

    assert fused == pytest.approx({"A": 1 / 61, "B": 1 / 63})


def test_rrf_of_nothing_is_empty() -> None:
    assert rrf_fuse([[], []]) == []


def test_rrf_rejects_negative_k() -> None:
    with pytest.raises(ValueError, match="k"):
        rrf_fuse([["A"]], k=-1)


# --- HybridClauseRetriever ------------------------------------------------------------------------


async def test_fuses_lexical_and_vector_rankings() -> None:
    lexical = _Ranked([("SK-6.2", FT), ("SK-3.1", FT)])
    vector = _Ranked([("SK-3.1", VEC), ("SK-4.1", VEC)])

    found = await HybridClauseRetriever(lexical, vector).retrieve(VERSION, "tiền giường", limit=5)

    assert _ids(found) == ["SK-3.1", "SK-6.2", "SK-4.1"]
    assert {r.method for r in found} == {RetrievalMethod.HYBRID}
    assert found[0].score == pytest.approx(1 / 62 + 1 / 61)


async def test_exact_code_matches_stay_first_whatever_the_vectors_say() -> None:
    lexical = _Ranked([("SK-4.2", RetrievalMethod.EXACT), ("SK-6.2", FT)])
    vector = _Ranked([("SK-6.2", VEC), ("SK-4.2", VEC)])

    found = await HybridClauseRetriever(lexical, vector).retrieve(VERSION, "SK-4.2 nói gì", limit=5)

    assert [(r.clause.clause_id, r.method) for r in found] == [
        ("SK-4.2", RetrievalMethod.EXACT),
        ("SK-6.2", RetrievalMethod.HYBRID),
    ]


async def test_asks_each_side_for_the_candidate_pool_and_cuts_to_limit() -> None:
    lexical = _Ranked([(f"SK-1.{i}", FT) for i in range(1, 9)])
    vector = _Ranked([(f"SK-2.{i}", VEC) for i in range(1, 9)])

    found = await HybridClauseRetriever(lexical, vector, candidates=20).retrieve(VERSION, "q", limit=3)

    assert lexical.limits == [20]
    assert vector.limits == [20]
    assert _ids(found) == ["SK-1.1", "SK-2.1", "SK-1.2"]


async def test_candidate_pool_never_smaller_than_limit() -> None:
    lexical = _Ranked([])
    vector = _Ranked([])

    await HybridClauseRetriever(lexical, vector, candidates=5).retrieve(VERSION, "q", limit=10)

    assert lexical.limits == [10]
    assert vector.limits == [10]


async def test_falls_back_to_lexical_when_embeddings_are_unavailable(
    caplog: pytest.LogCaptureFixture,
) -> None:
    lexical = _Ranked([("SK-6.2", FT), ("SK-3.1", FT), ("SK-4.1", FT)])
    vector = _Ranked([], error=EmbeddingUnavailableError("CONNECTION", "ConnectError"))

    with caplog.at_level(logging.WARNING):
        found = await HybridClauseRetriever(lexical, vector).retrieve(VERSION, "tiền giường", limit=2)

    assert [(r.clause.clause_id, r.method) for r in found] == [("SK-6.2", FT), ("SK-3.1", FT)]
    assert "CONNECTION" in caplog.text
    assert "tiền giường" not in caplog.text


async def test_other_vector_errors_are_not_swallowed() -> None:
    lexical = _Ranked([("SK-6.2", FT)])
    vector = _Ranked([], error=RuntimeError("lỗi lập trình"))

    with pytest.raises(RuntimeError):
        await HybridClauseRetriever(lexical, vector).retrieve(VERSION, "q")


async def test_non_positive_limit_returns_nothing_without_querying() -> None:
    lexical = _Ranked([("SK-6.2", FT)])
    vector = _Ranked([("SK-6.2", VEC)])

    assert await HybridClauseRetriever(lexical, vector).retrieve(VERSION, "q", limit=0) == []
    assert lexical.limits == []
    assert vector.limits == []


async def test_fetch_goes_to_the_lexical_store_in_requested_order() -> None:
    lexical = _Ranked([])
    vector = _Ranked([])

    found = await HybridClauseRetriever(lexical, vector).fetch(VERSION, ["SK-5.2", "SK-5.1"])

    assert [c.clause_id for c in found] == ["SK-5.2", "SK-5.1"]
    assert lexical.fetched == [(VERSION, ("SK-5.2", "SK-5.1"))]
