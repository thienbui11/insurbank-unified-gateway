from pathlib import Path

import pytest

from insurbank_ai.core.config import ClauseRetrieval, Settings


def test_defaults_match_design(monkeypatch: pytest.MonkeyPatch) -> None:
    for name in ("OLLAMA_VISION_MODEL", "OLLAMA_VISION_DIGEST", "JWT_ISSUER_URI", "GEMINI_THINKING"):
        monkeypatch.delenv(name, raising=False)
    settings = Settings(_env_file=None)  # type: ignore[call-arg]

    assert settings.gemini_timeout_seconds == 60
    assert settings.gemini_thinking is False
    assert settings.ollama_vision_model == "qwen3-vl:8b-instruct"
    assert settings.ollama_vision_digest is None
    assert settings.ollama_timeout_seconds == 120
    assert settings.ollama_num_predict == 2048
    assert settings.prompts_dir == Path("prompts")
    assert settings.einvoice_registry_path is None
    assert settings.confidence_dir is None
    assert settings.ocr_worker_concurrency == 1
    assert settings.ocr_max_image_bytes == 5_242_880
    assert settings.ocr_result_retention_days == 7
    assert settings.jwt_issuer_uri == "http://localhost:9000/realms/insurbank"


def test_clause_retrieval_defaults_to_lexical_with_local_bge_m3(monkeypatch: pytest.MonkeyPatch) -> None:
    for name in ("CLAUSE_RETRIEVAL", "OLLAMA_EMBED_MODEL", "OLLAMA_EMBED_TIMEOUT_SECONDS"):
        monkeypatch.delenv(name, raising=False)
    settings = Settings(_env_file=None)

    assert settings.clause_retrieval is ClauseRetrieval.LEXICAL
    assert settings.ollama_embed_model == "bge-m3"
    assert settings.ollama_embed_timeout_seconds == 5


def test_clause_retrieval_reads_hybrid_from_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    monkeypatch.setenv("CLAUSE_RETRIEVAL", "hybrid")

    assert Settings(_env_file=None).clause_retrieval is ClauseRetrieval.HYBRID
