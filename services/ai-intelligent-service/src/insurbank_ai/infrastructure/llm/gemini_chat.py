"""Adapter chat bằng Gemini REST `generateContent` (ADR-0016: chỉ dữ liệu giả lập lên Gemini free tier).

- **Cổng giả lập lớp 2**: `data_class` của request không phải `SYNTHETIC` thì ném `NotSyntheticDataError`
  trước khi chạm mạng. Lớp 1 là `FallbackChatLLM`, định tuyến dữ liệu không nhãn sang Ollama.
- Văn bản đã được bên gọi che PII; adapter không tự che vì không biết trường nào là văn bản tự do.
- Kiểm tra phản hồi (HTTP, `promptFeedback`, `finishReason`) dùng chung với adapter vision, rồi đổi
  sang lỗi của port chat. Khóa API chỉ đi qua header `x-goog-api-key`.
"""

from typing import Final

import httpx
from pydantic import SecretStr

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.chat import (
    ChatCompletion,
    ChatOutputError,
    ChatRequest,
    ChatUnavailableError,
)
from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.application.ports.vision import (
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.infrastructure.llm.gemini_vision import (
    candidate_text,
    checked_payload,
    inline_schema_refs,
)
from insurbank_ai.infrastructure.llm.usage import gemini_usage

_ENDPOINT: Final = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
_DYNAMIC_THINKING: Final = -1


class NotSyntheticDataError(RuntimeError):
    """Lỗi lập trình: dữ liệu không mang nhãn SYNTHETIC đã tới adapter Gemini (không gửi đi)."""


class GeminiChatLLM:
    def __init__(
        self,
        client: httpx.AsyncClient,
        *,
        api_key: SecretStr | None,
        model: str,
        timeout: float,
        thinking: bool,
    ) -> None:
        self._client = client
        self._api_key = api_key
        self._model = model
        self._timeout = timeout
        self._thinking = thinking

    async def complete_json(self, request: ChatRequest) -> ChatCompletion:
        # Lớp 2 của cổng giả lập: kiểm tra trước mọi việc khác.
        if request.data_class is not DataClass.SYNTHETIC:
            raise NotSyntheticDataError("Dữ liệu không có nhãn data_class=SYNTHETIC: từ chối gửi lên Gemini")
        if self._api_key is None or not self._api_key.get_secret_value():
            raise ChatUnavailableError(UnavailableReason.NOT_CONFIGURED, "Chưa cấu hình GEMINI_API_KEY")

        body = {
            "systemInstruction": {"parts": [{"text": request.system}]},
            "contents": [{"role": "user", "parts": [{"text": request.user}]}],
            "generationConfig": {
                "temperature": 0,
                "responseMimeType": "application/json",
                "responseJsonSchema": inline_schema_refs(dict(request.response_schema)),
                "thinkingConfig": {"thinkingBudget": _DYNAMIC_THINKING if self._thinking else 0},
            },
        }
        try:
            response = await self._client.post(
                _ENDPOINT.format(model=self._model),
                json=body,
                headers={"x-goog-api-key": self._api_key.get_secret_value()},
                timeout=self._timeout,
            )
        except httpx.TimeoutException as exc:
            raise ChatUnavailableError(UnavailableReason.TIMEOUT, type(exc).__name__) from None
        except httpx.TransportError as exc:
            raise ChatUnavailableError(UnavailableReason.CONNECTION, type(exc).__name__) from None
        usage: TokenUsage | None = None
        try:
            payload = checked_payload(response)
            usage = gemini_usage(payload)
            text = candidate_text(payload)
        except ExtractorUnavailable as unavailable:
            raise ChatUnavailableError(unavailable.reason, unavailable.detail) from None
        except ExtractionUnparseable as unparseable:
            # `detail` chỉ mô tả lỗi (HTTP, bị cắt); nguyên văn đầu ra nằm ở `raw_output`, không mang theo.
            raise ChatOutputError(unparseable.detail, usage) from None
        return ChatCompletion(text=text, provider="gemini", model=self._model, usage=usage)
