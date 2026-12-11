import httpx
import pytest

from insurbank_ai.core.config import Settings, VisionProvider
from insurbank_ai.infrastructure.llm.factory import build_vision_extractor
from insurbank_ai.infrastructure.llm.fallback import FallbackVisionExtractor


def _settings(provider: VisionProvider) -> Settings:
    return Settings(vision_provider=provider, _env_file=None)  # type: ignore[call-arg]


async def test_gemini_provider_builds_fallback_chain_with_primary() -> None:
    async with httpx.AsyncClient() as client:
        extractor = build_vision_extractor(_settings(VisionProvider.GEMINI), client)

    assert isinstance(extractor, FallbackVisionExtractor)
    assert extractor._primary is not None


async def test_ollama_provider_builds_local_only_chain() -> None:
    async with httpx.AsyncClient() as client:
        extractor = build_vision_extractor(_settings(VisionProvider.OLLAMA), client)

    assert isinstance(extractor, FallbackVisionExtractor)
    assert extractor._primary is None


async def test_fake_provider_is_rejected_at_runtime() -> None:
    async with httpx.AsyncClient() as client:
        with pytest.raises(ValueError, match="fake"):
            build_vision_extractor(_settings(VisionProvider.FAKE), client)
