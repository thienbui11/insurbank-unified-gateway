"""Use case tính vector cho điều khoản chưa có (thiết kế tuần 8, mục 13), với kho và model giả."""

import uuid
from collections.abc import Sequence
from uuid import UUID

import pytest

from insurbank_ai.application.policy.embed_clauses import EmbedClauses, EmbedResult, embedding_text
from insurbank_ai.application.ports.embeddings import EmbeddingUnavailableError, PendingClause, Vector

MODEL = "bge-m3"


def _pending(n: int) -> list[PendingClause]:
    return [PendingClause(uuid.UUID(int=i + 1), f"Tiêu đề {i}", f"Nội dung {i}") for i in range(n)]


class _Store:
    def __init__(self, pending: list[PendingClause], already_saved: set[UUID] | None = None) -> None:
        self._pending = pending
        self.saved: dict[UUID, Vector] = {}
        self.batches: list[int] = []
        self._already = already_saved or set()

    async def pending(self, model: str) -> list[PendingClause]:
        assert model == MODEL
        return [p for p in self._pending if p.chunk_id not in self.saved]

    async def save(self, model: str, vectors: Sequence[tuple[UUID, Vector]]) -> int:
        assert model == MODEL
        self.batches.append(len(vectors))
        added = 0
        for chunk_id, vector in vectors:
            if chunk_id in self._already or chunk_id in self.saved:
                continue
            self.saved[chunk_id] = vector
            added += 1
        return added


class _Embedder:
    def __init__(self, fail_on_call: int | None = None) -> None:
        self.calls: list[list[str]] = []
        self._fail_on_call = fail_on_call

    @property
    def model(self) -> str:
        return MODEL

    async def embed(self, texts: Sequence[str]) -> list[Vector]:
        self.calls.append(list(texts))
        if self._fail_on_call == len(self.calls):
            raise EmbeddingUnavailableError("CONNECTION", "ConnectError")
        return [(float(len(t)), 1.0) for t in texts]


def test_embedding_text_is_title_then_text() -> None:
    assert embedding_text("Tiền giường", "Tối đa 1.500.000 đồng/ngày.") == (
        "Tiền giường\nTối đa 1.500.000 đồng/ngày."
    )


async def test_embeds_every_pending_clause_in_batches() -> None:
    store = _Store(_pending(5))
    embedder = _Embedder()

    result = await EmbedClauses(store, embedder, batch_size=2).execute()

    assert result == EmbedResult(embedded=5, skipped=0)
    assert [len(c) for c in embedder.calls] == [2, 2, 1]
    assert store.batches == [2, 2, 1]
    assert embedder.calls[0] == ["Tiêu đề 0\nNội dung 0", "Tiêu đề 1\nNội dung 1"]
    assert store.saved[uuid.UUID(int=1)] == (float(len("Tiêu đề 0\nNội dung 0")), 1.0)


async def test_nothing_pending_calls_no_model() -> None:
    embedder = _Embedder()

    result = await EmbedClauses(_Store([]), embedder).execute()

    assert result == EmbedResult(embedded=0, skipped=0)
    assert embedder.calls == []


async def test_rows_written_meanwhile_by_another_run_are_counted_as_skipped() -> None:
    pending = _pending(3)
    store = _Store(pending, already_saved={pending[1].chunk_id})

    result = await EmbedClauses(store, _Embedder(), batch_size=10).execute()

    assert result == EmbedResult(embedded=2, skipped=1)


async def test_model_failure_stops_and_keeps_batches_already_saved() -> None:
    store = _Store(_pending(5))

    with pytest.raises(EmbeddingUnavailableError):
        await EmbedClauses(store, _Embedder(fail_on_call=2), batch_size=2).execute()

    assert set(store.saved) == {uuid.UUID(int=1), uuid.UUID(int=2)}


def test_batch_size_must_be_positive() -> None:
    with pytest.raises(ValueError, match="batch_size"):
        EmbedClauses(_Store([]), _Embedder(), batch_size=0)
