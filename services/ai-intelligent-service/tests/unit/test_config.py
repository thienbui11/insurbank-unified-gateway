from pathlib import Path

import pytest

from insurbank_ai.core.config import Settings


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
