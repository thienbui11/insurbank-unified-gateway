"""Lớp đo quanh model: trả nguyên kết quả, ném nguyên lỗi, và không bỏ sót lời gọi bị hủy vì quá trần."""

import asyncio
import logging
from collections.abc import Awaitable, Callable

import pytest
from prometheus_client import CollectorRegistry, Histogram

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.chat import (
    ChatCompletion,
    ChatOutputError,
    ChatRequest,
    ChatUnavailableError,
)
from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType
from insurbank_ai.infrastructure.llm.metered import MeteredChatLLM, MeteredVisionExtractor
from insurbank_ai.infrastructure.llm.metrics import LlmMetrics, Provider
from insurbank_ai.infrastructure.llm.ollama_model import OllamaModelRejected

EXTRACTION = ExtractionResult(
    extraction=InvoiceExtraction(invoice_type=InvoiceType.HOSPITAL),
    extractor_id="ollama",
    raw_output="{}",
    usage=TokenUsage(26, 298),
)
COMPLETION = ChatCompletion(text="{}", provider="ollama", model="m", usage=TokenUsage(26, 298))
REQUEST = ChatRequest(system="s", user="u", response_schema={}, data_class=DataClass.UNMARKED)


class _Clock:
    def __init__(self) -> None:
        self.now = 1000.0

    def __call__(self) -> float:
        return self.now


class _Model:
    """Model giả cho cả hai port; `behavior` chạy trong lúc "gọi model"."""

    def __init__(self, clock: _Clock, behavior: Callable[[], Awaitable[None]] | None = None) -> None:
        self._clock = clock
        self._behavior = behavior
        self.ready_checks = 0

    async def check_ready(self) -> None:
        self.ready_checks += 1

    async def _run(self) -> None:
        self._clock.now += 7
        if self._behavior is not None:
            await self._behavior()

    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        await self._run()
        return EXTRACTION

    async def complete_json(self, request: ChatRequest) -> ChatCompletion:
        await self._run()
        return COMPLETION


class _WithoutReadiness:
    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        return EXTRACTION

    async def complete_json(self, request: ChatRequest) -> ChatCompletion:
        return COMPLETION


Call = Callable[[], Awaitable[object]]


def _call(
    operation: str, registry: CollectorRegistry, behavior: Callable[[], Awaitable[None]] | None
) -> Call:
    clock = _Clock()
    model = _Model(clock, behavior)
    metrics = LlmMetrics(registry)
    if operation == "vision":
        extractor = MeteredVisionExtractor(model, Provider.OLLAMA, metrics, clock)
        return lambda: extractor.extract(b"img", InvoiceType.HOSPITAL)
    chat = MeteredChatLLM(model, Provider.OLLAMA, metrics, clock)
    return lambda: chat.complete_json(REQUEST)


def _raises(error: BaseException) -> Callable[[], Awaitable[None]]:
    async def behavior() -> None:
        raise error

    return behavior


def _counts(registry: CollectorRegistry) -> dict[tuple[str, str, str], float]:
    """(operation, provider, outcome) → số lời gọi, chỉ những chuỗi khác 0."""
    return {
        (s.labels["operation"], s.labels["provider"], s.labels["outcome"]): s.value
        for metric in registry.collect()
        for s in metric.samples
        if s.name == "ai_llm_request_duration_seconds_count" and s.value
    }


def _tokens(registry: CollectorRegistry, operation: str) -> tuple[float | None, float | None]:
    labels = {"operation": operation, "provider": "ollama"}
    return (
        registry.get_sample_value("ai_llm_tokens_total", {**labels, "kind": "input"}),
        registry.get_sample_value("ai_llm_tokens_total", {**labels, "kind": "output"}),
    )


@pytest.mark.parametrize(("operation", "expected"), [("vision", EXTRACTION), ("chat", COMPLETION)])
async def test_returns_same_result_and_records_it(operation: str, expected: object) -> None:
    registry = CollectorRegistry()

    result = await _call(operation, registry, None)()

    assert result is expected
    assert _counts(registry) == {(operation, "ollama", "ok"): 1}
    labels = {"operation": operation, "provider": "ollama", "outcome": "ok"}
    assert registry.get_sample_value("ai_llm_request_duration_seconds_sum", labels) == 7
    assert _tokens(registry, operation) == (26, 298)


def _unparseable() -> ExtractionUnparseable:
    error = ExtractionUnparseable("bị cắt", "{")
    error.usage = TokenUsage(26, 2048)
    return error


@pytest.mark.parametrize(
    ("operation", "error", "outcome", "tokens"),
    [
        ("vision", ExtractorUnavailable(UnavailableReason.TIMEOUT, "x"), "unavailable", (0, 0)),
        ("vision", _unparseable(), "unparseable", (26, 2048)),
        ("vision", RuntimeError("lạ"), "error", (0, 0)),
        ("chat", ChatUnavailableError(UnavailableReason.TIMEOUT, "x"), "unavailable", (0, 0)),
        ("chat", ChatOutputError("bị cắt", TokenUsage(26, 2048)), "unparseable", (26, 2048)),
        ("chat", RuntimeError("lạ"), "error", (0, 0)),
    ],
)
async def test_reraises_same_error(
    operation: str, error: Exception, outcome: str, tokens: tuple[int, int]
) -> None:
    registry = CollectorRegistry()

    with pytest.raises(type(error)) as caught:
        await _call(operation, registry, _raises(error))()

    assert caught.value is error
    assert _counts(registry) == {(operation, "ollama", outcome): 1}
    assert _tokens(registry, operation) == tokens


@pytest.mark.parametrize("operation", ["vision", "chat"])
async def test_records_call_cancelled_by_deadline(operation: str) -> None:
    """`AssessClaim` cắt LLM bằng `asyncio.timeout`: lời gọi chậm nhất kết thúc bằng `CancelledError`."""
    registry = CollectorRegistry()
    call = _call(operation, registry, lambda: asyncio.sleep(30))

    with pytest.raises(TimeoutError):
        async with asyncio.timeout(0.01):
            await call()

    assert _counts(registry) == {(operation, "ollama", "cancelled"): 1}


@pytest.fixture
def broken_metrics(monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture) -> None:
    def broken(self: Histogram, amount: float, exemplar: object = None) -> None:
        raise ValueError("chi tiết nội bộ")

    monkeypatch.setattr(Histogram, "observe", broken)
    caplog.set_level(logging.WARNING)


@pytest.mark.usefixtures("broken_metrics")
@pytest.mark.parametrize(("operation", "expected"), [("vision", EXTRACTION), ("chat", COMPLETION)])
async def test_metric_failure_keeps_result(
    operation: str, expected: object, caplog: pytest.LogCaptureFixture
) -> None:
    assert await _call(operation, CollectorRegistry(), None)() is expected
    assert "ValueError" in caplog.text
    assert "chi tiết nội bộ" not in caplog.text


@pytest.mark.usefixtures("broken_metrics")
@pytest.mark.parametrize("operation", ["vision", "chat"])
async def test_metric_failure_keeps_original_error(operation: str) -> None:
    error = RuntimeError("gốc")

    with pytest.raises(RuntimeError) as caught:
        await _call(operation, CollectorRegistry(), _raises(error))()

    assert caught.value is error


@pytest.mark.parametrize("wrapper", [MeteredVisionExtractor, MeteredChatLLM])
async def test_forwards_readiness_check(
    wrapper: type[MeteredVisionExtractor] | type[MeteredChatLLM], monkeypatch: pytest.MonkeyPatch
) -> None:
    """Chuỗi dự phòng chỉ kiểm model khi adapter có `check_ready`: bọc mà không chuyển tiếp thì model
    thinking hoặc sai digest lọt qua lúc khởi động."""
    model = _Model(_Clock())
    metered = wrapper(model, Provider.OLLAMA, LlmMetrics(CollectorRegistry()))

    await metered.check_ready()

    assert model.ready_checks == 1

    async def rejected() -> None:
        raise OllamaModelRejected("thinking")

    monkeypatch.setattr(model, "check_ready", rejected)
    with pytest.raises(OllamaModelRejected):
        await metered.check_ready()

    await wrapper(_WithoutReadiness(), Provider.GEMINI, LlmMetrics(CollectorRegistry())).check_ready()
