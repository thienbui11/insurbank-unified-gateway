"""Dựng bộ tra cứu điều khoản theo `CLAUSE_RETRIEVAL`; không gọi DB hay Ollama lúc dựng."""

import httpx
from sqlalchemy.ext.asyncio import AsyncEngine, create_async_engine

from insurbank_ai.application.policy.hybrid_retrieval import HybridClauseRetriever
from insurbank_ai.core.config import ClauseRetrieval, Settings
from insurbank_ai.infrastructure.vectorstore.factory import (
    BATCH_EMBED_TIMEOUT_SECONDS,
    build_clause_retriever,
    build_embedder,
)
from insurbank_ai.infrastructure.vectorstore.lexical_retriever import PostgresLexicalClauseRetriever


def _settings(retrieval: ClauseRetrieval) -> Settings:
    return Settings(_env_file=None, clause_retrieval=retrieval)


def _engine() -> AsyncEngine:
    # Engine không kết nối cho tới khi có truy vấn: dựng ở đây không cần PostgreSQL.
    return create_async_engine("postgresql+asyncpg://u:p@localhost:1/none")


def test_lexical_setting_builds_the_week7_retriever() -> None:
    client = httpx.AsyncClient(base_url="http://ollama.test")

    retriever = build_clause_retriever(_settings(ClauseRetrieval.LEXICAL), _engine(), client)

    assert isinstance(retriever, PostgresLexicalClauseRetriever)


def test_hybrid_setting_builds_hybrid_retriever() -> None:
    client = httpx.AsyncClient(base_url="http://ollama.test")

    retriever = build_clause_retriever(_settings(ClauseRetrieval.HYBRID), _engine(), client)

    assert isinstance(retriever, HybridClauseRetriever)


def test_embedder_uses_configured_model() -> None:
    settings = Settings(_env_file=None, ollama_embed_model="custom-embed")

    assert build_embedder(settings, httpx.AsyncClient(base_url="http://ollama.test")).model == "custom-embed"


def test_batch_embedder_gets_the_long_timeout_query_embedder_the_short_one() -> None:
    settings = Settings(_env_file=None, ollama_embed_timeout_seconds=5)
    client = httpx.AsyncClient(base_url="http://ollama.test")

    assert build_embedder(settings, client).timeout == 5
    assert build_embedder(settings, client, batch=True).timeout == BATCH_EMBED_TIMEOUT_SECONDS == 120
