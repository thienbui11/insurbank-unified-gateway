"""Chuỗi dự phòng Gemini -> Ollama cho vision (thiết kế OCR, mục 5.2 và 5.3) và chat (tuần 8).

- Chỉ chuyển sang extractor local khi extractor chính **không khả dụng** (`ExtractorUnavailable`).
  Không bao giờ chuyển vì chất lượng: `ExtractionUnparseable` được ném lại nguyên vẹn, vì đổi model
  để "thử lại cho đến khi ra kết quả ưng ý" làm mất khả năng kiểm toán. Nếu chính extractor dự phòng
  trả đầu ra hỏng, lỗi được gắn thêm `fallback_reason` để job FAILED vẫn ghi vì sao không dùng Gemini.
- Ảnh không có nhãn `SYNTHETIC` (ADR-0009) chỉ đi Ollama, kể cả khi Ollama lỗi: không bao giờ lên Gemini.
- Chat theo cùng hai quy tắc, với nhãn là `ChatRequest.data_class` (nhãn của ảnh gốc).
"""

import logging
from collections.abc import Callable
from dataclasses import replace
from typing import Final, Protocol, runtime_checkable

from insurbank_ai.application.ocr.data_class import DataClass, read_data_class
from insurbank_ai.application.ports.chat import (
    ChatCompletion,
    ChatLLMPort,
    ChatRequest,
    ChatUnavailableError,
)
from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
    VisionExtractorPort,
)
from insurbank_ai.domain.invoice.extraction import InvoiceType

logger = logging.getLogger(__name__)

NOT_SYNTHETIC: Final = "NOT_SYNTHETIC"

_FALLBACK_REASONS: Final[dict[UnavailableReason, str]] = {
    UnavailableReason.RATE_LIMITED: "GEMINI_RATE_LIMITED",
    UnavailableReason.SERVER_ERROR: "GEMINI_UNAVAILABLE",
    UnavailableReason.TIMEOUT: "GEMINI_UNAVAILABLE",
    UnavailableReason.CONNECTION: "GEMINI_UNAVAILABLE",
    UnavailableReason.NOT_CONFIGURED: "GEMINI_UNAVAILABLE",
    UnavailableReason.AUTH: "GEMINI_AUTH",
    UnavailableReason.BLOCKED: "GEMINI_BLOCKED",
}

FALLBACK_REASONS: Final = (NOT_SYNTHETIC, *dict.fromkeys(_FALLBACK_REASONS.values()))
"""Tập đóng các lý do chuyển model: nhãn số liệu và dashboard dựa vào nó."""


def _ignore(reason: str) -> None:
    """Mặc định khi bên gọi không cần biết chuyển model."""


@runtime_checkable
class ReadinessCheck(Protocol):
    async def check_ready(self) -> None: ...


class FallbackVisionExtractor:
    def __init__(
        self,
        primary: VisionExtractorPort | None,
        local: VisionExtractorPort,
        on_fallback: Callable[[str], None] = _ignore,
    ) -> None:
        self._primary = primary
        self._local = local
        self._on_fallback = on_fallback

    async def check_ready(self) -> None:
        """Gọi khi khởi động: kiểm extractor local nếu nó có bước kiểm (Ollama chặn model có thinking
        hoặc lệch digest ghim bằng `OllamaModelRejected`). Gemini không có bước kiểm khởi động."""
        if isinstance(self._local, ReadinessCheck):
            await self._local.check_ready()

    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        if self._primary is None:
            return await self._local.extract(image, invoice_type)
        if read_data_class(image) is not DataClass.SYNTHETIC:
            reason = NOT_SYNTHETIC
        else:
            try:
                return await self._primary.extract(image, invoice_type)
            except ExtractorUnavailable as unavailable:
                reason = _FALLBACK_REASONS[unavailable.reason]
        # Báo trước khi gọi model local: cả hai model cùng chết là lúc cần thấy nhất.
        self._on_fallback(reason)
        return await self._extract_local(image, invoice_type, reason)

    async def _extract_local(self, image: bytes, invoice_type: InvoiceType, reason: str) -> ExtractionResult:
        try:
            result = await self._local.extract(image, invoice_type)
        except ExtractionUnparseable as unparseable:
            unparseable.fallback_reason = reason
            raise
        logger.warning("Vision fallback: reason=%s", reason)
        return replace(result, fallback_reason=reason)


class FallbackChatLLM:
    def __init__(
        self,
        primary: ChatLLMPort | None,
        local: ChatLLMPort,
        on_fallback: Callable[[str], None] = _ignore,
    ) -> None:
        self._primary = primary
        self._local = local
        self._on_fallback = on_fallback

    async def check_ready(self) -> None:
        """Gọi khi khởi động: kiểm model local (Ollama chặn model thinking hoặc lệch digest ghim)."""
        if isinstance(self._local, ReadinessCheck):
            await self._local.check_ready()

    async def complete_json(self, request: ChatRequest) -> ChatCompletion:
        if self._primary is None:
            return await self._local.complete_json(request)
        if request.data_class is not DataClass.SYNTHETIC:
            reason = NOT_SYNTHETIC
        else:
            try:
                return await self._primary.complete_json(request)
            except ChatUnavailableError as unavailable:
                reason = _FALLBACK_REASONS[unavailable.reason]
        self._on_fallback(reason)
        completion = await self._local.complete_json(request)
        logger.warning("Chat fallback: reason=%s", reason)
        return replace(completion, fallback_reason=reason)
