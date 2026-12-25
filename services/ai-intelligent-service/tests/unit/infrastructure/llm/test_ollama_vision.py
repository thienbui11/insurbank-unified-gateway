"""Kiểm tra adapter Ollama bằng `httpx.MockTransport`, không cần mạng (thiết kế OCR, mục 5.2)."""

import base64
import json
from collections.abc import Callable

import httpx
import pytest

from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.llm.invoice_schema import response_json_schema
from insurbank_ai.infrastructure.llm.ollama_vision import (
    READINESS_RECHECK_SECONDS,
    OllamaModelRejected,
    OllamaVisionExtractor,
)
from insurbank_ai.infrastructure.llm.prompts import Prompt

MODEL = "qwen3-vl:4b-instruct"
DIGEST = "abc123def456"
PROMPT = Prompt(name="ocr_invoice", version="v1", text="Đọc hóa đơn.")
INVOICE_JSON = json.dumps({"invoice_number": "0001234", "total_amount": "150000"})

Handler = Callable[[httpx.Request], httpx.Response]


def _router(
    capabilities: list[str] | None = None, digest: str = DIGEST, chat: Handler | None = None
) -> Handler:
    caps = ["completion", "vision"] if capabilities is None else capabilities

    def handle(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/show":
            # Khóa `thinking` cấp cao nhất phải bị bỏ qua: chỉ `capabilities` có nghĩa.
            return httpx.Response(200, json={"capabilities": caps, "thinking": "unrelated"})
        if request.url.path == "/api/tags":
            return httpx.Response(200, json={"models": [{"name": MODEL, "model": MODEL, "digest": digest}]})
        if request.url.path == "/api/chat" and chat is not None:
            return chat(request)
        return httpx.Response(404)

    return handle


def _chat_ok(request: httpx.Request) -> httpx.Response:
    return httpx.Response(200, json={"message": {"content": INVOICE_JSON}, "done_reason": "stop"})


class _FakeMonotonic:
    """Đồng hồ đơn điệu điều khiển tay: test không ngủ."""

    def __init__(self) -> None:
        self.now = 1000.0

    def __call__(self) -> float:
        return self.now


def _extractor(
    handler: Handler, digest: str | None = None, monotonic: _FakeMonotonic | None = None
) -> OllamaVisionExtractor:
    client = httpx.AsyncClient(transport=httpx.MockTransport(handler), base_url="http://ollama.test")
    return OllamaVisionExtractor(
        client,
        model=MODEL,
        digest=digest,
        prompt=PROMPT,
        timeout=5.0,
        num_predict=2048,
        monotonic=monotonic or _FakeMonotonic(),
    )


class _SwitchableOllama:
    """Ollama giả có thể "bật" (đang tắt → từ chối kết nối) và "kéo model" về sau; đếm lần gọi /api/show."""

    def __init__(self, *, up: bool, pulled: bool, capabilities: list[str] | None = None) -> None:
        self.up = up
        self.pulled = pulled
        self.capabilities = capabilities
        self.show_calls = 0

    def __call__(self, request: httpx.Request) -> httpx.Response:
        if not self.up:
            raise httpx.ConnectError("down")
        if request.url.path == "/api/show":
            self.show_calls += 1
            if not self.pulled:
                return httpx.Response(404, json={"error": "model not found"})
        if request.url.path == "/api/tags" and not self.pulled:
            return httpx.Response(200, json={"models": []})
        return _router(capabilities=self.capabilities, chat=_chat_ok)(request)


async def test_check_ready_rejects_thinking_model() -> None:
    extractor = _extractor(_router(capabilities=["completion", "vision", "thinking"]))

    with pytest.raises(OllamaModelRejected):
        await extractor.check_ready()


async def test_check_ready_ignores_top_level_thinking_key() -> None:
    extractor = _extractor(_router(chat=_chat_ok))

    await extractor.check_ready()

    assert extractor.ready is True


async def test_check_ready_rejects_digest_mismatch() -> None:
    extractor = _extractor(_router(digest="other"), digest=DIGEST)

    with pytest.raises(OllamaModelRejected):
        await extractor.check_ready()


async def test_check_ready_not_ready_when_digest_lookup_fails() -> None:
    def handle(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/show":
            return httpx.Response(200, json={"capabilities": ["completion", "vision"]})
        return httpx.Response(500)

    extractor = _extractor(handle, digest=DIGEST)

    await extractor.check_ready()

    assert extractor.ready is False


async def test_check_ready_accepts_pinned_digest_with_sha256_prefix() -> None:
    extractor = _extractor(_router(), digest=f"sha256:{DIGEST}")

    await extractor.check_ready()

    assert extractor.ready is True


async def test_check_ready_marks_not_ready_when_model_missing() -> None:
    extractor = _extractor(lambda request: httpx.Response(404))

    await extractor.check_ready()

    assert extractor.ready is False
    with pytest.raises(ExtractorUnavailable) as caught:
        await extractor.extract(b"img", InvoiceType.HOSPITAL)
    assert caught.value.reason is UnavailableReason.NOT_CONFIGURED


async def test_check_ready_marks_not_ready_when_ollama_unreachable() -> None:
    def refuse(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("down")

    extractor = _extractor(refuse)

    await extractor.check_ready()

    assert extractor.ready is False


async def test_request_body_pins_options() -> None:
    seen: list[dict[str, object]] = []

    def chat(request: httpx.Request) -> httpx.Response:
        seen.append(json.loads(request.content))
        return _chat_ok(request)

    extractor = _extractor(_router(chat=chat))
    await extractor.check_ready()
    await extractor.extract(b"image-bytes", InvoiceType.GARAGE)

    body = seen[0]
    assert body["model"] == MODEL
    assert body["think"] is False
    assert body["stream"] is False
    assert body["format"] == response_json_schema()
    assert body["options"] == {"temperature": 0, "num_ctx": 16384, "num_predict": 2048}
    message = body["messages"][0]  # type: ignore[index]
    assert message["images"] == [base64.b64encode(b"image-bytes").decode("ascii")]
    assert message["content"].startswith(PROMPT.text)
    assert "GARAGE" in message["content"]


@pytest.mark.parametrize(
    ("handler", "reason"),
    [
        (lambda request: httpx.Response(429), UnavailableReason.RATE_LIMITED),
        (lambda request: httpx.Response(500), UnavailableReason.SERVER_ERROR),
        (lambda request: (_ for _ in ()).throw(httpx.ReadTimeout("slow")), UnavailableReason.TIMEOUT),
        (lambda request: (_ for _ in ()).throw(httpx.ConnectError("down")), UnavailableReason.CONNECTION),
    ],
)
async def test_maps_errors(handler: Handler, reason: UnavailableReason) -> None:
    extractor = _extractor(_router(chat=handler))
    await extractor.check_ready()

    with pytest.raises(ExtractorUnavailable) as caught:
        await extractor.extract(b"img", InvoiceType.HOSPITAL)

    assert caught.value.reason is reason


async def test_bad_request_is_unparseable_not_unavailable() -> None:
    extractor = _extractor(_router(chat=lambda request: httpx.Response(400, text="bad")))
    await extractor.check_ready()

    with pytest.raises(ExtractionUnparseable):
        await extractor.extract(b"img", InvoiceType.HOSPITAL)


async def test_done_reason_length_is_unparseable() -> None:
    def truncated(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"message": {"content": '{"invoice_'}, "done_reason": "length"})

    extractor = _extractor(_router(chat=truncated))
    await extractor.check_ready()

    with pytest.raises(ExtractionUnparseable) as caught:
        await extractor.extract(b"img", InvoiceType.HOSPITAL)
    assert caught.value.raw_output == '{"invoice_'


async def test_result_records_model_digest_and_prompt_version() -> None:
    extractor = _extractor(_router(chat=_chat_ok), digest=f"sha256:{DIGEST}")
    await extractor.check_ready()

    result = await extractor.extract(b"img", InvoiceType.HOSPITAL)

    assert result.extractor_id == "ollama"
    assert result.model_digest == DIGEST
    assert result.model_version == MODEL
    assert result.prompt_version == "v1"
    assert result.raw_output == INVOICE_JSON
    assert result.fallback_reason is None


async def test_extract_rechecks_readiness_after_interval_when_ollama_was_down_at_startup() -> None:
    ollama = _SwitchableOllama(up=False, pulled=True)
    clock = _FakeMonotonic()
    extractor = _extractor(ollama, monotonic=clock)
    await extractor.check_ready()
    assert extractor.ready is False

    ollama.up = True
    clock.now += READINESS_RECHECK_SECONDS
    result = await extractor.extract(b"img", InvoiceType.HOSPITAL)

    assert extractor.ready is True
    assert result.model_digest == DIGEST


async def test_extract_does_not_recheck_within_interval() -> None:
    ollama = _SwitchableOllama(up=True, pulled=False)
    clock = _FakeMonotonic()
    extractor = _extractor(ollama, monotonic=clock)
    await extractor.check_ready()
    ollama.pulled = True  # đã kéo model, nhưng chưa tới lượt kiểm lại

    clock.now += READINESS_RECHECK_SECONDS - 1
    with pytest.raises(ExtractorUnavailable) as caught:
        await extractor.extract(b"img", InvoiceType.HOSPITAL)

    assert caught.value.reason is UnavailableReason.NOT_CONFIGURED
    assert ollama.show_calls == 1


async def test_extract_succeeds_after_model_is_pulled_later() -> None:
    ollama = _SwitchableOllama(up=True, pulled=False)
    clock = _FakeMonotonic()
    extractor = _extractor(ollama, digest=DIGEST, monotonic=clock)
    await extractor.check_ready()
    assert extractor.ready is False

    clock.now += READINESS_RECHECK_SECONDS
    with pytest.raises(ExtractorUnavailable):  # vẫn chưa kéo: kiểm lại rồi vẫn NOT_CONFIGURED
        await extractor.extract(b"img", InvoiceType.HOSPITAL)
    assert ollama.show_calls == 2

    ollama.pulled = True
    clock.now += READINESS_RECHECK_SECONDS
    result = await extractor.extract(b"img", InvoiceType.HOSPITAL)

    assert ollama.show_calls == 3
    assert result.model_digest == DIGEST


async def test_lazy_recheck_still_rejects_thinking_model() -> None:
    ollama = _SwitchableOllama(up=False, pulled=True, capabilities=["completion", "vision", "thinking"])
    clock = _FakeMonotonic()
    extractor = _extractor(ollama, monotonic=clock)
    await extractor.check_ready()

    ollama.up = True
    clock.now += READINESS_RECHECK_SECONDS
    with pytest.raises(OllamaModelRejected):
        await extractor.extract(b"img", InvoiceType.HOSPITAL)
    assert extractor.ready is False


async def test_check_ready_resets_digest_when_model_no_longer_listed() -> None:
    listed = True

    def handle(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/tags" and not listed:
            return httpx.Response(200, json={"models": []})
        return _router(chat=_chat_ok)(request)

    extractor = _extractor(handle)
    await extractor.check_ready()
    listed = False
    await extractor.check_ready()

    result = await extractor.extract(b"img", InvoiceType.HOSPITAL)

    assert result.model_digest is None


@pytest.mark.parametrize(
    "chat",
    [
        lambda request: httpx.Response(200, json={"message": {"content": "{"}, "done_reason": "length"}),
        lambda request: httpx.Response(200, json={"message": {"content": "xin chào"}, "done_reason": "stop"}),
        lambda request: httpx.Response(400, text="bad"),
    ],
)
async def test_unparseable_carries_extractor_model_digest_and_prompt(chat: Handler) -> None:
    extractor = _extractor(_router(chat=chat), digest=DIGEST)
    await extractor.check_ready()

    with pytest.raises(ExtractionUnparseable) as caught:
        await extractor.extract(b"img", InvoiceType.HOSPITAL)

    error = caught.value
    assert (error.extractor_id, error.model_version, error.prompt_version) == ("ollama", MODEL, "v1")
    assert error.model_digest == DIGEST


async def _extract(content: str, done_reason: str, **counts: int) -> ExtractionResult:
    body = {"message": {"content": content}, "done_reason": done_reason, **counts}
    extractor = _extractor(_router(chat=lambda request: httpx.Response(200, json=body)))
    await extractor.check_ready()
    return await extractor.extract(b"img", InvoiceType.HOSPITAL)


async def test_reports_token_usage() -> None:
    result = await _extract(INVOICE_JSON, "stop", prompt_eval_count=26, eval_count=298)

    assert result.usage == TokenUsage(26, 298)


@pytest.mark.parametrize(("content", "done_reason"), [('{"invoice_', "length"), ("xin chào", "stop")])
async def test_reports_token_usage_of_unparseable_output(content: str, done_reason: str) -> None:
    with pytest.raises(ExtractionUnparseable) as caught:
        await _extract(content, done_reason, prompt_eval_count=26, eval_count=2048)

    assert caught.value.usage == TokenUsage(26, 2048)


async def test_works_without_token_usage() -> None:
    result = await _extract(INVOICE_JSON, "stop")

    assert result.raw_output == INVOICE_JSON
    assert result.usage is None
