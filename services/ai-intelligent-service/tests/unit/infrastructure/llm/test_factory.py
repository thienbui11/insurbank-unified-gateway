from collections.abc import Awaitable, Callable

import httpx
import pytest
from prometheus_client import CollectorRegistry

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.chat import ChatRequest, ChatUnavailableError
from insurbank_ai.application.ports.vision import ExtractorUnavailable
from insurbank_ai.core.config import ChatProvider, Settings, VisionProvider
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.llm.factory import (
    build_chat_llm,
    build_claim_auditor,
    build_vision_extractor,
)
from insurbank_ai.infrastructure.llm.fallback import FallbackChatLLM, FallbackVisionExtractor
from insurbank_ai.infrastructure.llm.metered import MeteredChatLLM, MeteredVisionExtractor
from insurbank_ai.infrastructure.llm.metrics import LlmMetrics
from insurbank_ai.infrastructure.llm.ollama_model import OllamaModelRejected
from tests.unit.infrastructure.llm.test_fallback import SYNTHETIC


def _metrics() -> LlmMetrics:
    return LlmMetrics(CollectorRegistry())


def _settings(provider: VisionProvider) -> Settings:
    return Settings(vision_provider=provider, _env_file=None)


async def test_gemini_provider_builds_fallback_chain_with_primary() -> None:
    async with httpx.AsyncClient() as client:
        extractor = build_vision_extractor(_settings(VisionProvider.GEMINI), client, _metrics())

    assert isinstance(extractor, FallbackVisionExtractor)
    assert extractor._primary is not None


async def test_ollama_provider_builds_local_only_chain() -> None:
    async with httpx.AsyncClient() as client:
        extractor = build_vision_extractor(_settings(VisionProvider.OLLAMA), client, _metrics())

    assert isinstance(extractor, FallbackVisionExtractor)
    assert extractor._primary is None


async def test_fake_provider_is_rejected_at_runtime() -> None:
    async with httpx.AsyncClient() as client:
        with pytest.raises(ValueError, match="fake"):
            build_vision_extractor(_settings(VisionProvider.FAKE), client, _metrics())


def _chat_settings(provider: ChatProvider) -> Settings:
    return Settings(chat_provider=provider, _env_file=None)


async def test_chat_gemini_provider_builds_fallback_chain_with_primary() -> None:
    async with httpx.AsyncClient() as client:
        chat = build_chat_llm(_chat_settings(ChatProvider.GEMINI), client, _metrics())

    assert isinstance(chat, FallbackChatLLM)
    assert chat._primary is not None


async def test_chat_ollama_provider_builds_local_only_chain_with_a_locally_available_model() -> None:
    settings = _chat_settings(ChatProvider.OLLAMA)
    async with httpx.AsyncClient() as client:
        chat = build_chat_llm(settings, client, _metrics())

    assert chat._primary is None
    assert settings.ollama_chat_model == "qwen3-vl:4b-instruct"


async def test_chat_fake_provider_is_rejected_at_runtime() -> None:
    async with httpx.AsyncClient() as client:
        with pytest.raises(ValueError, match="fake"):
            build_chat_llm(_chat_settings(ChatProvider.FAKE), client, _metrics())


async def test_claim_auditor_uses_the_active_claim_audit_prompt() -> None:
    async with httpx.AsyncClient() as client:
        auditor = build_claim_auditor(_chat_settings(ChatProvider.OLLAMA), client, _metrics())

    assert auditor._prompt.name == "claim_audit"


async def test_builds_metered_adapters() -> None:
    """Mỗi model được bọc riêng và mang đúng nhãn: nhầm nhãn thì dashboard đổ lỗi cho sai model."""
    async with httpx.AsyncClient() as client:
        vision = build_vision_extractor(_settings(VisionProvider.GEMINI), client, _metrics())
        chat = build_chat_llm(_chat_settings(ChatProvider.GEMINI), client, _metrics())

    for chain, wrapper in ((vision, MeteredVisionExtractor), (chat, MeteredChatLLM)):
        assert isinstance(chain._primary, wrapper)
        assert isinstance(chain._local, wrapper)
        assert (chain._primary.provider, chain._local.provider) == ("gemini", "ollama")


async def test_fallback_is_counted_for_the_right_operation() -> None:
    """Không có khóa Gemini: chuyển sang Ollama (đang tắt), không gửi gì ra ngoài."""
    registry = CollectorRegistry()
    metrics = LlmMetrics(registry)
    requests: list[httpx.Request] = []

    def refuse(request: httpx.Request) -> httpx.Response:
        requests.append(request)
        raise httpx.ConnectError("down")

    settings = Settings(
        vision_provider=VisionProvider.GEMINI,
        chat_provider=ChatProvider.GEMINI,
        gemini_api_key=None,
        _env_file=None,
    )
    async with httpx.AsyncClient(
        transport=httpx.MockTransport(refuse), base_url="http://ollama.test"
    ) as client:
        with pytest.raises(ExtractorUnavailable):
            await build_vision_extractor(settings, client, metrics).extract(SYNTHETIC, InvoiceType.HOSPITAL)
        with pytest.raises(ChatUnavailableError):
            await build_chat_llm(settings, client, metrics).complete_json(
                ChatRequest("s", "u", {}, DataClass.SYNTHETIC)
            )

    assert {request.url.host for request in requests} == {"ollama.test"}
    for operation in ("vision", "chat"):
        labels = {"operation": operation, "reason": "GEMINI_UNAVAILABLE"}
        assert registry.get_sample_value("ai_llm_fallbacks_total", labels) == 1


def _build_vision(client: httpx.AsyncClient) -> Callable[[], Awaitable[None]]:
    return build_vision_extractor(_settings(VisionProvider.OLLAMA), client, _metrics()).check_ready


def _build_auditor(client: httpx.AsyncClient) -> Callable[[], Awaitable[None]]:
    return build_claim_auditor(_chat_settings(ChatProvider.OLLAMA), client, _metrics()).check_ready


@pytest.mark.parametrize("build", [_build_vision, _build_auditor])
async def test_rejected_model_still_blocks_startup(
    build: Callable[[httpx.AsyncClient], Callable[[], Awaitable[None]]],
) -> None:
    """Lớp đo nằm giữa chuỗi dự phòng và Ollama không được làm mất bước kiểm model lúc khởi động."""

    def thinking(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"capabilities": ["completion", "thinking"]})

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(thinking), base_url="http://ollama.test"
    ) as client:
        with pytest.raises(OllamaModelRejected):
            await build(client)()
