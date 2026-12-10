"""Kiểm tra adapter Ollama bằng `httpx.MockTransport`, không cần mạng (thiết kế OCR, mục 5.2)."""

import base64
import json
from collections.abc import Callable

import httpx
import pytest

from insurbank_ai.application.ports.vision import (
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.llm.invoice_schema import response_json_schema
from insurbank_ai.infrastructure.llm.ollama_vision import OllamaModelRejected, OllamaVisionExtractor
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


def _extractor(handler: Handler, digest: str | None = None) -> OllamaVisionExtractor:
    client = httpx.AsyncClient(transport=httpx.MockTransport(handler), base_url="http://ollama.test")
    return OllamaVisionExtractor(
        client, model=MODEL, digest=digest, prompt=PROMPT, timeout=5.0, num_predict=2048
    )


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
