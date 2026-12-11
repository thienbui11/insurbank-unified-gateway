"""Dựng extractor thật từ `Settings` (composition root của tầng vision).

Không gọi mạng ở đây: `OllamaVisionExtractor.check_ready()` do lifespan của ứng dụng gọi sau.
Prompt được nạp đúng một lần và dùng chung cho cả hai adapter, nên version prompt luôn khớp.
"""

import httpx

from insurbank_ai.core.config import Settings, VisionProvider
from insurbank_ai.infrastructure.llm.fallback import FallbackVisionExtractor
from insurbank_ai.infrastructure.llm.gemini_vision import GeminiVisionExtractor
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
