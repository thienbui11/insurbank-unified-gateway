"""Adapter đọc hóa đơn bằng Ollama chạy local (thiết kế OCR, mục 5.2; ADR-0016).

Gọi `/api/chat` bằng httpx trực tiếp để phân loại chính xác lỗi và giữ nguyên văn đầu ra.
Kiểm tra model (thinking, digest ghim, tự kiểm lại khi Ollama lên sau) nằm ở `OllamaModelGuard`, dùng
chung với adapter chat; model chưa sẵn sàng thì `extract` báo `NOT_CONFIGURED`.
"""

import base64
import logging
import time
from collections.abc import Callable
from typing import Final

import httpx

from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.llm.invoice_schema import parse_extraction, response_json_schema
from insurbank_ai.infrastructure.llm.ollama_model import (
    READINESS_RECHECK_SECONDS,
    OllamaModelGuard,
    OllamaModelRejected,
)
from insurbank_ai.infrastructure.llm.prompts import Prompt
from insurbank_ai.infrastructure.llm.usage import ollama_usage

_logger = logging.getLogger(__name__)

_NUM_CTX: Final = 16384

__all__ = ["READINESS_RECHECK_SECONDS", "OllamaModelRejected", "OllamaVisionExtractor"]


class OllamaVisionExtractor:
    def __init__(
        self,
        client: httpx.AsyncClient,
        *,
        model: str,
        digest: str | None,
        prompt: Prompt,
        timeout: float,
        num_predict: int,
        monotonic: Callable[[], float] = time.monotonic,
    ) -> None:
        self._client = client
        self._model = model
        self._prompt = prompt
        self._timeout = timeout
        self._num_predict = num_predict
        self._guard = OllamaModelGuard(
            client, model=model, digest=digest, timeout=timeout, purpose="OCR", monotonic=monotonic
        )

    @property
    def ready(self) -> bool:
        return self._guard.ready

    @property
    def extractor_id(self) -> str:
        return "ollama"

    async def check_ready(self) -> None:
        """Kiểm tra model khi khởi động (xem `OllamaModelGuard.check`).

        Raises:
            OllamaModelRejected: model có `thinking` trong `capabilities`, hoặc digest khác giá trị ghim.
        """
        await self._guard.check()

    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        if not await self._guard.ensure_ready():
            raise ExtractorUnavailable(
                UnavailableReason.NOT_CONFIGURED, f"Model Ollama {self._model} chưa sẵn sàng"
            )
        body = {
            "model": self._model,
            "messages": [
                {
                    "role": "user",
                    "content": f"{self._prompt.text}\n\nLoại tài liệu: {invoice_type.value}",
                    "images": [base64.b64encode(image).decode("ascii")],
                }
            ],
            "format": response_json_schema(),
            "stream": False,
            "think": False,
            "options": {"temperature": 0, "num_ctx": _NUM_CTX, "num_predict": self._num_predict},
        }
        try:
            response = await self._client.post("/api/chat", json=body, timeout=self._timeout)
        except httpx.TimeoutException as exc:
            raise ExtractorUnavailable(UnavailableReason.TIMEOUT, type(exc).__name__) from exc
        except httpx.TransportError as exc:
            raise ExtractorUnavailable(UnavailableReason.CONNECTION, type(exc).__name__) from exc
        try:
            return self._result(response, invoice_type)
        except ExtractionUnparseable as unparseable:
            # Job thất bại vẫn phải truy được model, digest và prompt đã đọc (thiết kế 5.7).
            unparseable.attach_extractor(
                self.extractor_id, self._model, self._prompt.version, self._guard.digest
            )
            raise

    def _result(self, response: httpx.Response, invoice_type: InvoiceType) -> ExtractionResult:
        status = response.status_code
        if status == httpx.codes.TOO_MANY_REQUESTS:
            raise ExtractorUnavailable(UnavailableReason.RATE_LIMITED, "HTTP 429")
        if status >= 500:
            raise ExtractorUnavailable(UnavailableReason.SERVER_ERROR, f"HTTP {status}")
        if status != httpx.codes.OK:
            _logger.error("Ollama từ chối request (HTTP %s): lỗi lập trình", status)
            raise ExtractionUnparseable(f"Ollama trả HTTP {status}", response.text[:500])

        payload = response.json()
        content = str((payload.get("message") or {}).get("content") or "")
        usage = ollama_usage(payload)
        try:
            if payload.get("done_reason") == "length":
                raise ExtractionUnparseable("Đầu ra bị cắt do chạm num_predict", content)
            extraction = parse_extraction(content, invoice_type)
        except ExtractionUnparseable as unparseable:
            unparseable.usage = usage
            raise
        return ExtractionResult(
            extraction=extraction,
            extractor_id=self.extractor_id,
            raw_output=content,
            model_version=self._model,
            prompt_version=self._prompt.version,
            model_digest=self._guard.digest,
            usage=usage,
        )
