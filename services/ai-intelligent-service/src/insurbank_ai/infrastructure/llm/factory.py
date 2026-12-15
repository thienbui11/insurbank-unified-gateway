"""Dựng extractor và LLM chat thật từ `Settings` (composition root của tầng LLM).

Không gọi mạng ở đây: `OllamaVisionExtractor.check_ready()` do lifespan của ứng dụng gọi sau.
Prompt được nạp đúng một lần và dùng chung cho cả hai adapter, nên version prompt luôn khớp.
"""

import httpx

from insurbank_ai.core.config import ChatProvider, Settings, VisionProvider
from insurbank_ai.infrastructure.llm.claim_auditor import LlmClaimAuditor
from insurbank_ai.infrastructure.llm.fallback import FallbackChatLLM, FallbackVisionExtractor
from insurbank_ai.infrastructure.llm.gemini_chat import GeminiChatLLM
from insurbank_ai.infrastructure.llm.gemini_vision import GeminiVisionExtractor
from insurbank_ai.infrastructure.llm.ollama_chat import OllamaChatLLM
from insurbank_ai.infrastructure.llm.ollama_vision import OllamaVisionExtractor
from insurbank_ai.infrastructure.llm.prompts import load_prompt


def build_vision_extractor(settings: Settings, client: httpx.AsyncClient) -> FallbackVisionExtractor:
    """`gemini` -> Gemini rồi Ollama; `ollama` -> chỉ Ollama.

    Luôn trả chuỗi dự phòng, kể cả khi chỉ có Ollama: cổng nhãn `SYNTHETIC` nằm trong chuỗi này, nên
    không có đường nào dựng Gemini trần. Bên gọi chạy `check_ready()` trước khi nhận job.

    Raises:
        ValueError: `fake` (extractor giả chỉ dựng trong test/eval, không bao giờ từ cấu hình chạy thật).
    """
    if settings.vision_provider is VisionProvider.FAKE:
        raise ValueError(
            "vision_provider=fake không dùng được ở runtime: extractor giả chỉ dựng trong test/eval"
        )
    prompt = load_prompt(settings.prompts_dir)
    local = OllamaVisionExtractor(
        client,
        model=settings.ollama_vision_model,
        digest=settings.ollama_vision_digest,
        prompt=prompt,
        timeout=settings.ollama_timeout_seconds,
        num_predict=settings.ollama_num_predict,
    )
    if settings.vision_provider is VisionProvider.OLLAMA:
        return FallbackVisionExtractor(None, local)
    gemini = GeminiVisionExtractor(
        client,
        api_key=settings.gemini_api_key,
        model=settings.gemini_model,
        prompt=prompt,
        timeout=settings.gemini_timeout_seconds,
        thinking=settings.gemini_thinking,
    )
    return FallbackVisionExtractor(gemini, local)


def build_chat_llm(settings: Settings, client: httpx.AsyncClient) -> FallbackChatLLM:
    """`gemini` -> Gemini (chỉ dữ liệu SYNTHETIC) rồi Ollama; `ollama` -> chỉ Ollama.

    Như vision, luôn trả chuỗi dự phòng để cổng `data_class` không bao giờ bị bỏ qua. Bên gọi chạy
    `check_ready()` khi khởi động.

    Raises:
        ValueError: `fake` (bên gọi tự quyết thay thế, không dựng LLM thật từ cấu hình giả).
    """
    if settings.chat_provider is ChatProvider.FAKE:
        raise ValueError("chat_provider=fake không dựng được LLM chat thật")
    local = OllamaChatLLM(
        client,
        model=settings.ollama_chat_model,
        digest=settings.ollama_chat_digest,
        timeout=settings.ollama_timeout_seconds,
        num_predict=settings.ollama_chat_num_predict,
    )
    if settings.chat_provider is ChatProvider.OLLAMA:
        return FallbackChatLLM(None, local)
    gemini = GeminiChatLLM(
        client,
        api_key=settings.gemini_api_key,
        model=settings.gemini_model,
        timeout=settings.gemini_timeout_seconds,
        thinking=settings.gemini_thinking,
    )
    return FallbackChatLLM(gemini, local)


def build_claim_auditor(settings: Settings, client: httpx.AsyncClient) -> LlmClaimAuditor:
    """Auditor dùng prompt `claim_audit` đang `active` (nạp một lần lúc khởi động)."""
    return LlmClaimAuditor(build_chat_llm(settings, client), load_prompt(settings.prompts_dir, "claim_audit"))
