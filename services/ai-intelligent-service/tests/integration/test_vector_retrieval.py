"""Vector điều khoản và tra cứu vector/lai trên PostgreSQL + pgvector thật (thiết kế tuần 8, mục 13).

Model embedding là bản giả xác định: băm từng token (cùng `tokenize` với phía nạp) vào 1024 ô rồi chuẩn
hóa L2, nên câu hỏi chung từ với điều khoản thì gần điều khoản đó. Không cần Ollama.
"""

import asyncio
import hashlib
import math
import uuid
from collections.abc import Awaitable, Callable, Sequence
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

import pytest
from alembic import command
from alembic.config import Config
from sqlalchemy import text
from sqlalchemy.exc import DBAPIError, IntegrityError
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.application.policy.embed_clauses import EmbedClauses, EmbedResult
from insurbank_ai.application.policy.hybrid_retrieval import HybridClauseRetriever
from insurbank_ai.application.policy.ingest_clauses import IngestClauses
from insurbank_ai.application.ports.clauses import RetrievalMethod, RetrievedClause
from insurbank_ai.application.ports.embeddings import EmbeddingUnavailableError, Vector
from insurbank_ai.domain.policy.clause import tokenize
from insurbank_ai.infrastructure.persistence.db import create_db_engine
from insurbank_ai.infrastructure.system import UuidV7Generator
from insurbank_ai.infrastructure.vectorstore.clause_store import PostgresClauseStore
from insurbank_ai.infrastructure.vectorstore.embedding_store import PostgresClauseEmbeddingStore
from insurbank_ai.infrastructure.vectorstore.lexical_retriever import PostgresLexicalClauseRetriever
from insurbank_ai.infrastructure.vectorstore.vector_retriever import PostgresVectorClauseRetriever

pytestmark = pytest.mark.integration

RULES_DIR = Path(__file__).resolve().parents[4] / "mock-data" / "policy-rules"
SK = "SK-2026.1"
XE = "XE-2026.1"
DIMS = 1024
NOW = datetime(2026, 12, 15, 8, 0, tzinfo=UTC)


class _Clock:
    def now(self) -> datetime:
        return NOW


class _HashingEmbedder:
    def __init__(self, model: str = "hash-test", fail: bool = False) -> None:
        self._model = model
        self._fail = fail
        self.calls = 0

    @property
    def model(self) -> str:
        return self._model

    async def embed(self, texts: Sequence[str]) -> list[Vector]:
        self.calls += 1
        if self._fail:
            raise EmbeddingUnavailableError("CONNECTION", "ConnectError")
        return [_hash_vector(t) for t in texts]


def _hash_vector(value: str) -> Vector:
    cells = [0.0] * DIMS
    for token in tokenize(value):
        cells[int(hashlib.sha256(token.encode()).hexdigest(), 16) % DIMS] += 1.0
    norm = math.sqrt(sum(c * c for c in cells)) or 1.0
    return tuple(c / norm for c in cells)


def _run[T](pg_url: str, work: Callable[[AsyncEngine], Awaitable[T]]) -> T:
    async def go() -> T:
        engine = create_db_engine(pg_url)
        try:
            return await work(engine)
        finally:
            await engine.dispose()

    return asyncio.run(go())


def _sql(pg_url: str, sql: str, params: dict[str, Any] | None = None) -> list[Any]:
    async def work(engine: AsyncEngine) -> list[Any]:
        async with engine.begin() as conn:
            result = await conn.execute(text(sql), params or {})
            return list(result.all()) if result.returns_rows else []

    return _run(pg_url, work)


def _embed(pg_url: str, embedder: _HashingEmbedder) -> EmbedResult:
    async def work(engine: AsyncEngine) -> EmbedResult:
        store = PostgresClauseEmbeddingStore(engine, _Clock())
        return await EmbedClauses(store, embedder).execute()

    return _run(pg_url, work)


def _vector_search(
    pg_url: str, version: str, query: str, embedder: _HashingEmbedder, limit: int = 5
) -> list[RetrievedClause]:
    async def work(engine: AsyncEngine) -> list[RetrievedClause]:
        return await PostgresVectorClauseRetriever(engine, embedder).retrieve(version, query, limit)

    return _run(pg_url, work)


@pytest.fixture
def loaded(alembic_config: Config, pg_url: str) -> str:
    command.upgrade(alembic_config, "head")

    async def work(engine: AsyncEngine) -> None:
        store = PostgresClauseStore(engine, _Clock(), UuidV7Generator(_Clock()))
        documents = {p.name: p.read_text(encoding="utf-8") for p in sorted(RULES_DIR.glob("*.md"))}
        await IngestClauses(store).execute(documents)

    _run(pg_url, work)
    return pg_url


def test_migration_creates_embedding_table_with_fixed_dimension(alembic_config: Config, pg_url: str) -> None:
    command.upgrade(alembic_config, "head")

    constraints = {
        r[0]
        for r in _sql(
            pg_url, "SELECT conname FROM pg_constraint WHERE conrelid = 'clause_embeddings'::regclass"
        )
    }
    assert {"pk_clause_embeddings", "fk_clause_embeddings_chunk", "ck_clause_embeddings_model"} <= constraints
    column_type = _sql(
        pg_url,
        "SELECT format_type(atttypid, atttypmod) FROM pg_attribute "
        "WHERE attrelid = 'clause_embeddings'::regclass AND attname = 'embedding'",
    )
    assert column_type == [("vector(1024)",)]


def test_database_rejects_vector_of_wrong_dimension_and_unknown_chunk(loaded: str) -> None:
    chunk_id = _sql(loaded, "SELECT id FROM policy_chunks LIMIT 1")[0][0]
    insert = (
        "INSERT INTO clause_embeddings (chunk_id, model, embedding, created_at) "
        "VALUES (:c, 'm', CAST(:e AS vector), now())"
    )
    with pytest.raises(DBAPIError, match="expected 1024 dimensions"):
        _sql(loaded, insert, {"c": chunk_id, "e": "[1,2,3]"})
    with pytest.raises(IntegrityError, match="fk_clause_embeddings_chunk"):
        _sql(loaded, insert, {"c": uuid.uuid4(), "e": str([0.0] * DIMS)})


def test_embeds_every_clause_once_per_model(loaded: str) -> None:
    assert _embed(loaded, _HashingEmbedder()) == EmbedResult(embedded=18, skipped=0)

    again = _HashingEmbedder()
    assert _embed(loaded, again) == EmbedResult(embedded=0, skipped=0)
    assert again.calls == 0

    # Model khác là một bộ vector riêng.
    assert _embed(loaded, _HashingEmbedder(model="other")) == EmbedResult(embedded=18, skipped=0)
    assert _sql(loaded, "SELECT model, count(*) FROM clause_embeddings GROUP BY model ORDER BY model") == [
        ("hash-test", 18),
        ("other", 18),
    ]


def test_saving_the_same_rows_twice_adds_nothing_the_second_time(loaded: str) -> None:
    async def work(engine: AsyncEngine) -> tuple[int, int]:
        store = PostgresClauseEmbeddingStore(engine, _Clock())
        pending = await store.pending("m")
        rows = [(p.chunk_id, _hash_vector(p.title)) for p in pending[:3]]
        return await store.save("m", rows), await store.save("m", rows)

    assert _run(loaded, work) == (3, 0)


def test_stored_vector_round_trips(loaded: str) -> None:
    _embed(loaded, _HashingEmbedder())

    stored = _sql(
        loaded,
        "SELECT c.title, c.content, e.embedding::text FROM clause_embeddings e "
        "JOIN policy_chunks c ON c.id = e.chunk_id WHERE c.clause_id = 'SK-3.1' AND c.product_version = :v",
        {"v": SK},
    )
    title, content, embedding = stored[0]
    values = [float(v) for v in embedding.strip("[]").split(",")]
    assert values == pytest.approx(list(_hash_vector(f"{title}\n{content}")), abs=1e-6)


def test_vector_search_ranks_by_similarity_within_the_requested_version_only(loaded: str) -> None:
    _embed(loaded, _HashingEmbedder())
    title = _sql(
        loaded,
        "SELECT title FROM policy_chunks WHERE product_version = :v AND clause_id = 'SK-3.1'",
        {"v": SK},
    )[0][0]

    found = _vector_search(loaded, SK, title, _HashingEmbedder(), limit=20)

    assert found[0].clause.clause_id == "SK-3.1"
    assert found[0].method is RetrievalMethod.VECTOR
    assert {r.clause.product_version for r in found} == {SK}
    assert len(found) == 10  # mọi điều khoản của SK-2026.1, không cái nào của XE
    scores = [r.score for r in found]
    assert scores == sorted(scores, reverse=True)
    assert all(-1.0 - 1e-6 <= s <= 1.0 + 1e-6 for s in scores)


def test_vector_search_ignores_vectors_of_another_model(loaded: str) -> None:
    _embed(loaded, _HashingEmbedder(model="other"))

    assert _vector_search(loaded, SK, "tiền giường", _HashingEmbedder()) == []


def test_vector_search_with_blank_query_or_no_limit_calls_no_model(loaded: str) -> None:
    embedder = _HashingEmbedder()

    assert _vector_search(loaded, SK, "   ", embedder) == []
    assert _vector_search(loaded, SK, "tiền giường", embedder, limit=0) == []
    assert embedder.calls == 0


def test_vector_fetch_returns_requested_clauses_in_order(loaded: str) -> None:
    async def work(engine: AsyncEngine) -> list[str]:
        retriever = PostgresVectorClauseRetriever(engine, _HashingEmbedder())
        return [c.clause_id for c in await retriever.fetch(SK, ["SK-5.2", "XE-5.1", "SK-5.1"])]

    assert _run(loaded, work) == ["SK-5.2", "SK-5.1"]


def test_hybrid_on_postgres_pins_exact_code_and_falls_back_without_embeddings(loaded: str) -> None:
    _embed(loaded, _HashingEmbedder())

    async def work(engine: AsyncEngine, embedder: _HashingEmbedder) -> list[tuple[str, RetrievalMethod]]:
        lexical = PostgresLexicalClauseRetriever(engine)
        hybrid = HybridClauseRetriever(lexical, PostgresVectorClauseRetriever(engine, embedder))
        return [(r.clause.clause_id, r.method) for r in await hybrid.retrieve(SK, "SK-4.2 tiền giường", 3)]

    working = _run(loaded, lambda e: work(e, _HashingEmbedder()))
    assert working[0] == ("SK-4.2", RetrievalMethod.EXACT)
    assert {m for _, m in working[1:]} == {RetrievalMethod.HYBRID}

    down = _run(loaded, lambda e: work(e, _HashingEmbedder(fail=True)))
    assert down[0] == ("SK-4.2", RetrievalMethod.EXACT)
    assert {m for _, m in down[1:]} == {RetrievalMethod.FULL_TEXT}
