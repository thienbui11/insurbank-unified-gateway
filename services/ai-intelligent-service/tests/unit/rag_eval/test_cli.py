"""CLI đo truy xuất: chọn bộ tra cứu theo `--retriever`, không gọi DB hay Ollama lúc dựng."""

import httpx
import pytest
from sqlalchemy.ext.asyncio import create_async_engine

from evals.rag.__main__ import RETRIEVERS, build_eval_retriever, parse_args
from insurbank_ai.application.policy.hybrid_retrieval import HybridClauseRetriever
from insurbank_ai.core.config import Settings
from insurbank_ai.infrastructure.vectorstore.lexical_retriever import PostgresLexicalClauseRetriever
from insurbank_ai.infrastructure.vectorstore.vector_retriever import PostgresVectorClauseRetriever


@pytest.mark.parametrize(
    ("kind", "expected"),
    [
        ("lexical", PostgresLexicalClauseRetriever),
        ("vector", PostgresVectorClauseRetriever),
        ("hybrid", HybridClauseRetriever),
    ],
)
def test_builds_the_requested_retriever(kind: str, expected: type) -> None:
    engine = create_async_engine("postgresql+asyncpg://u:p@localhost:1/none")
    settings = Settings(_env_file=None)

    retriever = build_eval_retriever(kind, settings, engine, httpx.AsyncClient(base_url="http://o.test"))

    assert isinstance(retriever, expected)


def test_retriever_defaults_to_lexical_and_rejects_unknown() -> None:
    assert parse_args(["run"]).retriever == "lexical"
    assert parse_args(["run", "--retriever", "hybrid"]).retriever == "hybrid"
    assert RETRIEVERS == ("lexical", "vector", "hybrid")
    with pytest.raises(SystemExit):
        parse_args(["run", "--retriever", "bm25"])
