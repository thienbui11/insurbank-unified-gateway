"""Adapter embedding bằng Ollama local (`POST /api/embed`, thiết kế tuần 8, mục 13).

Gửi cả lô văn bản trong một request, `truncate: true` để văn bản dài bị cắt thay vì lỗi. Kiểm chặt
đầu ra (đủ vector, đúng số chiều, toàn số hữu hạn) vì vector hỏng lưu vào DB sẽ làm sai mọi lần tra
sau đó mà không ai thấy. Lỗi và log không chứa văn bản đầu vào.
"""

import logging
import math
from collections.abc import Sequence
from typing import Final

import httpx

from insurbank_ai.application.ports.embeddings import EmbeddingUnavailableError, Vector
from insurbank_ai.application.ports.vision import UnavailableReason

_logger = logging.getLogger(__name__)

BAD_OUTPUT: Final = "BAD_OUTPUT"


class OllamaEmbedder:
    def __init__(self, client: httpx.AsyncClient, *, model: str, dimensions: int, timeout: float) -> None:
        self._client = client
        self._model = model
        self._dimensions = dimensions
        self._timeout = timeout

    @property
    def model(self) -> str:
        return self._model

    @property
    def timeout(self) -> float:
        return self._timeout

    async def embed(self, texts: Sequence[str]) -> list[Vector]:
        if not texts:
            return []
        body = {"model": self._model, "input": list(texts), "truncate": True}
        try:
            response = await self._client.post("/api/embed", json=body, timeout=self._timeout)
        except httpx.TimeoutException as exc:
            raise EmbeddingUnavailableError(UnavailableReason.TIMEOUT, type(exc).__name__) from None
        except httpx.TransportError as exc:
            raise EmbeddingUnavailableError(UnavailableReason.CONNECTION, type(exc).__name__) from None
        return self._vectors(response, expected=len(texts))

    def _vectors(self, response: httpx.Response, *, expected: int) -> list[Vector]:
        status = response.status_code
        if status == httpx.codes.NOT_FOUND:
            raise EmbeddingUnavailableError(
                UnavailableReason.NOT_CONFIGURED, f"Model {self._model} chưa có trên Ollama"
            )
        if status == httpx.codes.TOO_MANY_REQUESTS:
            raise EmbeddingUnavailableError(UnavailableReason.RATE_LIMITED, "HTTP 429")
        if status >= 500:
            raise EmbeddingUnavailableError(UnavailableReason.SERVER_ERROR, f"HTTP {status}")
        if status != httpx.codes.OK:
            _logger.error("Ollama từ chối request embedding (HTTP %s): lỗi lập trình", status)
            raise EmbeddingUnavailableError(BAD_OUTPUT, f"HTTP {status}")
        try:
            payload = response.json()
        except ValueError:
            raise EmbeddingUnavailableError(BAD_OUTPUT, "phản hồi không phải JSON") from None
        raw = payload.get("embeddings") if isinstance(payload, dict) else None
        if not isinstance(raw, list) or len(raw) != expected:
            raise EmbeddingUnavailableError(BAD_OUTPUT, f"cần {expected} vector")
        return [self._vector(item) for item in raw]

    def _vector(self, item: object) -> Vector:
        if not isinstance(item, list) or len(item) != self._dimensions:
            raise EmbeddingUnavailableError(BAD_OUTPUT, f"vector phải có {self._dimensions} chiều")
        values: list[float] = []
        for value in item:
            # bool là lớp con của int: loại riêng để `true` không thành 1.0.
            if isinstance(value, bool) or not isinstance(value, int | float) or not math.isfinite(value):
                raise EmbeddingUnavailableError(BAD_OUTPUT, "vector có phần tử không phải số hữu hạn")
            values.append(float(value))
        return tuple(values)
