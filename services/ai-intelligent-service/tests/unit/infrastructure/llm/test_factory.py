import httpx
import pytest

from insurbank_ai.core.config import ChatProvider, Settings, VisionProvider
from insurbank_ai.infrastructure.llm.factory import (
    build_chat_llm,
    build_claim_auditor,
    build_vision_extractor,
)
from insurbank_ai.infrastructure.llm.fallback import FallbackChatLLM, FallbackVisionExtractor
from insurbank_ai.infrastructure.llm.gemini_chat import GeminiChatLLM


def _settings(provider: VisionProvider) -> Settings:
    return Settings(vision_provider=provider, _env_file=None)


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


def _chat_settings(provider: ChatProvider) -> Settings:
    return Settings(chat_provider=provider, _env_file=None)


async def test_chat_gemini_provider_builds_fallback_chain_with_primary() -> None:
    async with httpx.AsyncClient() as client:
        chat = build_chat_llm(_chat_settings(ChatProvider.GEMINI), client)

    assert isinstance(chat, FallbackChatLLM)
    assert isinstance(chat._primary, GeminiChatLLM)


async def test_chat_ollama_provider_builds_local_only_chain_with_a_locally_available_model() -> None:
    settings = _chat_settings(ChatProvider.OLLAMA)
    async with httpx.AsyncClient() as client:
        chat = build_chat_llm(settings, client)

    assert chat._primary is None
    assert settings.ollama_chat_model == "qwen3-vl:4b-instruct"


async def test_chat_fake_provider_is_rejected_at_runtime() -> None:
    async with httpx.AsyncClient() as client:
        with pytest.raises(ValueError, match="fake"):
            build_chat_llm(_chat_settings(ChatProvider.FAKE), client)


async def test_claim_auditor_uses_the_active_claim_audit_prompt() -> None:
    async with httpx.AsyncClient() as client:
        auditor = build_claim_auditor(_chat_settings(ChatProvider.OLLAMA), client)

    assert auditor._prompt.name == "claim_audit"
