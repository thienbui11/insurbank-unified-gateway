"""Lớp đo quanh từng adapter model: cùng port, cùng kết quả, cùng lỗi, thêm một lần ghi số liệu.

Đo ở đây chứ không đo trong use case vì chỉ adapter biết lời gọi đi tới model nào; đo quanh cả chuỗi dự
phòng thì thời gian chờ Gemini hỏng sẽ cộng vào thời gian của Ollama.
"""

import asyncio
import time
from collections.abc import Awaitable, Callable
from typing import Protocol

from insurbank_ai.application.ports.chat import (
    ChatCompletion,
    ChatLLMPort,
    ChatOutputError,
    ChatRequest,
    ChatUnavailableError,
)
from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    VisionExtractorPort,
)
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.llm.fallback import ReadinessCheck
from insurbank_ai.infrastructure.llm.metrics import CallOutcome, LlmMetrics, Operation, Provider


class _HasUsage(Protocol):
    @property
    def usage(self) -> TokenUsage | None: ...


class _MeteredModel:
    def __init__(
        self,
        delegate: object,
        operation: Operation,
        provider: Provider,
        metrics: LlmMetrics,
        monotonic: Callable[[], float],
    ) -> None:
        self._readiness = delegate if isinstance(delegate, ReadinessCheck) else None
        self._operation = operation
        self.provider = provider
        self._metrics = metrics
        self._monotonic = monotonic

    async def check_ready(self) -> None:
        """Chuyển tiếp bước kiểm model lúc khởi động. Chuỗi dự phòng chỉ kiểm khi adapter có hàm này, nên
        thiếu nó thì model thinking hoặc sai digest ghim sẽ lọt qua mà không ai báo."""
        if self._readiness is not None:
            await self._readiness.check_ready()

    async def _measure[R: _HasUsage](self, call: Awaitable[R]) -> R:
        started = self._monotonic()
        outcome = CallOutcome.ERROR
        usage: TokenUsage | None = None
        try:
            result = await call
            outcome, usage = CallOutcome.OK, result.usage
            return result
        except asyncio.CancelledError:
            # Không phải `Exception`: `AssessClaim` cắt LLM bằng `asyncio.timeout`, và trần đó ngắn hơn
            # timeout của Ollama. Bỏ qua nhánh này là bỏ sót đúng những lời gọi chậm nhất.
            outcome = CallOutcome.CANCELLED
            raise
        except (ExtractorUnavailable, ChatUnavailableError):
            outcome = CallOutcome.UNAVAILABLE
            raise
        except (ExtractionUnparseable, ChatOutputError) as unusable:
            outcome, usage = CallOutcome.UNPARSEABLE, unusable.usage
            raise
        finally:
            seconds = self._monotonic() - started
            self._metrics.record_call(self._operation, self.provider, outcome, seconds, usage)


class MeteredVisionExtractor(_MeteredModel):
    def __init__(
        self,
        delegate: VisionExtractorPort,
        provider: Provider,
        metrics: LlmMetrics,
        monotonic: Callable[[], float] = time.monotonic,
    ) -> None:
        super().__init__(delegate, Operation.VISION, provider, metrics, monotonic)
        self._delegate = delegate

    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        return await self._measure(self._delegate.extract(image, invoice_type))


class MeteredChatLLM(_MeteredModel):
    def __init__(
        self,
        delegate: ChatLLMPort,
        provider: Provider,
        metrics: LlmMetrics,
        monotonic: Callable[[], float] = time.monotonic,
    ) -> None:
        super().__init__(delegate, Operation.CHAT, provider, metrics, monotonic)
        self._delegate = delegate

    async def complete_json(self, request: ChatRequest) -> ChatCompletion:
        return await self._measure(self._delegate.complete_json(request))
