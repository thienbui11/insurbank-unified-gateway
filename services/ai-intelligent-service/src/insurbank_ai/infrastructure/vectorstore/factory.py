"""Dựng bộ tra cứu điều khoản từ `Settings`. Không gọi DB hay Ollama ở đây."""

from typing import Final

import httpx
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.application.policy.hybrid_retrieval import HybridClauseRetriever
from insurbank_ai.application.ports.clauses import ClauseRetrieverPort
from insurbank_ai.core.config import ClauseRetrieval, Settings
from insurbank_ai.infrastructure.llm.ollama_embedder import OllamaEmbedder
from insurbank_ai.infrastructure.vectorstore.clause_table import EMBEDDING_DIMENSIONS
from insurbank_ai.infrastructure.vectorstore.lexical_retriever import PostgresLexicalClauseRetriever
from insurbank_ai.infrastructure.vectorstore.vector_retriever import PostgresVectorClauseRetriever

BATCH_EMBED_TIMEOUT_SECONDS: Final = 120.0
"""Cho lô (CLI tính vector, bộ đo): lần gọi đầu phải nạp model vào RAM (~3,4 s đo trên CPU máy dev) và
một lô 16 điều khoản dài mất vài giây. Câu hỏi lúc chạy dùng `OLLAMA_EMBED_TIMEOUT_SECONDS` (ngắn)."""


def build_embedder(settings: Settings, client: httpx.AsyncClient, *, batch: bool = False) -> OllamaEmbedder:
    """`client` có `base_url` là Ollama. `batch=True` cho việc chạy lô, không có người chờ."""
    return OllamaEmbedder(
        client,
        model=settings.ollama_embed_model,
        dimensions=EMBEDDING_DIMENSIONS,
        timeout=BATCH_EMBED_TIMEOUT_SECONDS if batch else settings.ollama_embed_timeout_seconds,
    )


def build_clause_retriever(
    settings: Settings, engine: AsyncEngine, client: httpx.AsyncClient
) -> ClauseRetrieverPort:
    lexical = PostgresLexicalClauseRetriever(engine)
    if settings.clause_retrieval is ClauseRetrieval.LEXICAL:
        return lexical
    vector = PostgresVectorClauseRetriever(engine, build_embedder(settings, client))
    return HybridClauseRetriever(lexical, vector)
