"""Lifespan dựng bộ tra cứu điều khoản: bật `hybrid` mà thiếu vector thì cảnh báo lúc khởi động."""

import logging
import uuid

import httpx
import pytest
from sqlalchemy.ext.asyncio import AsyncEngine, create_async_engine

from insurbank_ai.application.policy.hybrid_retrieval import HybridClauseRetriever
from insurbank_ai.application.ports.embeddings import PendingClause
from insurbank_ai.core.config import ClauseRetrieval, Settings
from insurbank_ai.infrastructure.vectorstore.lexical_retriever import PostgresLexicalClauseRetriever
from insurbank_ai.main import build_retriever


class _Store:
    def __init__(self, missing: int) -> None:
        self._missing = missing
        self.models: list[str] = []

    async def pending(self, model: str) -> list[PendingClause]:
        self.models.append(model)
        return [PendingClause(uuid.uuid4(), "t", "x") for _ in range(self._missing)]


def _engine() -> AsyncEngine:
    return create_async_engine("postgresql+asyncpg://u:p@localhost:1/none")


def _settings(retrieval: ClauseRetrieval) -> Settings:
    return Settings(_env_file=None, clause_retrieval=retrieval)


def _patch_store(monkeypatch: pytest.MonkeyPatch, store: _Store) -> None:
    monkeypatch.setattr("insurbank_ai.main.PostgresClauseEmbeddingStore", lambda *args: store)


async def test_lexical_does_not_look_at_vectors(monkeypatch: pytest.MonkeyPatch) -> None:
    store = _Store(missing=18)
    _patch_store(monkeypatch, store)

    retriever = await build_retriever(_settings(ClauseRetrieval.LEXICAL), _engine(), httpx.AsyncClient())

    assert isinstance(retriever, PostgresLexicalClauseRetriever)
    assert store.models == []


async def test_hybrid_warns_when_clauses_lack_vectors(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    store = _Store(missing=3)
    _patch_store(monkeypatch, store)

    with caplog.at_level(logging.WARNING):
        retriever = await build_retriever(_settings(ClauseRetrieval.HYBRID), _engine(), httpx.AsyncClient())

    assert isinstance(retriever, HybridClauseRetriever)
    assert store.models == ["bge-m3"]
    assert "3 điều khoản chưa có vector" in caplog.text
    assert "embed_clauses" in caplog.text


async def test_hybrid_is_quiet_when_every_clause_has_a_vector(
    monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture
) -> None:
    _patch_store(monkeypatch, _Store(missing=0))

    with caplog.at_level(logging.WARNING):
        await build_retriever(_settings(ClauseRetrieval.HYBRID), _engine(), httpx.AsyncClient())

    assert "chưa có vector" not in caplog.text
