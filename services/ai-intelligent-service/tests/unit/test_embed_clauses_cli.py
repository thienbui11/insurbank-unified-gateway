"""CLI tính vector điều khoản: mã thoát và thông báo, với hàm `embed` thay bằng bản giả."""

from collections.abc import Awaitable, Callable

import pytest

from insurbank_ai import embed_clauses
from insurbank_ai.application.policy.embed_clauses import EmbedResult
from insurbank_ai.application.ports.embeddings import EmbeddingUnavailableError
from insurbank_ai.infrastructure.llm.ollama_embedder import OllamaEmbedder
from insurbank_ai.infrastructure.vectorstore.factory import BATCH_EMBED_TIMEOUT_SECONDS


def _fake_embed(
    result: EmbedResult | Exception, seen: list[tuple[str, str, float]]
) -> Callable[[str, OllamaEmbedder], Awaitable[EmbedResult]]:
    async def embed(database_url: str, embedder: OllamaEmbedder) -> EmbedResult:
        seen.append((database_url, embedder.model, embedder.timeout))
        if isinstance(result, Exception):
            raise result
        return result

    return embed


def test_reports_counts_and_uses_configured_model(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    seen: list[tuple[str, str, float]] = []
    monkeypatch.setenv("DATABASE_URL", "postgresql+asyncpg://u:p@db/ai")
    monkeypatch.setenv("OLLAMA_EMBED_MODEL", "bge-m3")
    monkeypatch.setattr(embed_clauses, "embed", _fake_embed(EmbedResult(embedded=18, skipped=0), seen))

    assert embed_clauses.main([]) == 0

    assert seen == [("postgresql+asyncpg://u:p@db/ai", "bge-m3", BATCH_EMBED_TIMEOUT_SECONDS)]
    assert "18" in capsys.readouterr().out


def test_model_unavailable_exits_non_zero_with_reason(
    monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    error = EmbeddingUnavailableError("NOT_CONFIGURED", "Model bge-m3 chưa có trên Ollama")
    monkeypatch.setattr(embed_clauses, "embed", _fake_embed(error, []))

    assert embed_clauses.main([]) == 1

    err = capsys.readouterr().err
    assert "NOT_CONFIGURED" in err
    assert "ollama pull" in err
