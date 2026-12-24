"""Adapter chat bằng Ollama local (`/api/chat`, đầu ra ràng buộc bởi JSON Schema qua `format`).

Cùng chính sách với adapter vision: `think: false`, nhiệt độ 0, từ chối model thinking và model sai
digest ghim (`OllamaModelGuard`). Dữ liệu không rời máy nên không có cổng `data_class` ở đây.
Lỗi và log không chứa nội dung prompt hay đầu ra.
"""

import logging
import time
from collections.abc import Callable
from typing import Final

import httpx

from insurbank_ai.application.ports.chat import (
    ChatCompletion,
    ChatOutputError,
    ChatRequest,
    ChatUnavailableError,
)
from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.application.ports.vision import UnavailableReason
from insurbank_ai.infrastructure.llm.ollama_model import OllamaModelGuard
from insurbank_ai.infrastructure.llm.usage import ollama_usage

_logger = logging.getLogger(__name__)

_NUM_CTX: Final = 16384


class OllamaChatLLM:
    def __init__(
        self,
        client: httpx.AsyncClient,
        *,
        model: str,
        digest: str | None,
        timeout: float,
        num_predict: int,
        monotonic: Callable[[], float] = time.monotonic,
    ) -> None:
        self._client = client
        self._model = model
        self._timeout = timeout
        self._num_predict = num_predict
        self._guard = OllamaModelGuard(
            client, model=model, digest=digest, timeout=timeout, purpose="chat", monotonic=monotonic
        )

    async def check_ready(self) -> None:
        """Kiểm model khi khởi động; model chưa kéo về thì chỉ chưa sẵn sàng.

        Raises:
            OllamaModelRejected: model thinking hoặc sai digest ghim.
        """
        await self._guard.check()

    async def complete_json(self, request: ChatRequest) -> ChatCompletion:
        if not await self._guard.ensure_ready():
            raise ChatUnavailableError(
                UnavailableReason.NOT_CONFIGURED, f"Model Ollama {self._model} chưa sẵn sàng"
            )
        body = {
            "model": self._model,
            "messages": [
                {"role": "system", "content": request.system},
                {"role": "user", "content": request.user},
            ],
            "format": dict(request.response_schema),
            "stream": False,
            "think": False,
            "options": {"temperature": 0, "num_ctx": _NUM_CTX, "num_predict": self._num_predict},
        }
        try:
            response = await self._client.post("/api/chat", json=body, timeout=self._timeout)
        except httpx.TimeoutException as exc:
            raise ChatUnavailableError(UnavailableReason.TIMEOUT, type(exc).__name__) from None
        except httpx.TransportError as exc:
            raise ChatUnavailableError(UnavailableReason.CONNECTION, type(exc).__name__) from None
        text, usage = self._answer(response)
        return ChatCompletion(
            text=text,
            provider="ollama",
            model=self._model,
            model_digest=self._guard.digest,
            usage=usage,
        )

    @staticmethod
    def _answer(response: httpx.Response) -> tuple[str, TokenUsage | None]:
        status = response.status_code
        if status == httpx.codes.TOO_MANY_REQUESTS:
            raise ChatUnavailableError(UnavailableReason.RATE_LIMITED, "HTTP 429")
        if status >= 500:
            raise ChatUnavailableError(UnavailableReason.SERVER_ERROR, f"HTTP {status}")
        if status != httpx.codes.OK:
            _logger.error("Ollama từ chối request chat (HTTP %s): lỗi lập trình", status)
            raise ChatOutputError(f"Ollama trả HTTP {status}")
        try:
            payload = response.json()
        except ValueError:
            raise ChatOutputError("Phản hồi Ollama không phải JSON") from None
        content = str(((payload or {}).get("message") or {}).get("content") or "")
        usage = ollama_usage(payload)
        if payload.get("done_reason") == "length":
            raise ChatOutputError("Đầu ra bị cắt do chạm num_predict", usage)
        if not content.strip():
            raise ChatOutputError("Ollama trả nội dung rỗng", usage)
        return content, usage
