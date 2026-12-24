"""Kiểm tra adapter Gemini bằng `httpx.MockTransport`, không gọi API thật (thiết kế OCR, mục 5.2 và 5.3)."""

import base64
import json
import logging
import struct
import zlib
from collections.abc import Callable
from typing import Any

import httpx
import pytest
from pydantic import SecretStr

from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.application.ports.vision import (
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.llm.gemini_vision import (
    GeminiVisionExtractor,
    NotSyntheticImageError,
    inline_schema_refs,
)
from insurbank_ai.infrastructure.llm.invoice_schema import response_json_schema
from insurbank_ai.infrastructure.llm.prompts import Prompt

MODEL = "gemini-2.5-flash"
API_KEY = "AIza-super-secret-key-123"
PROMPT = Prompt(name="ocr_invoice", version="v1", text="Đọc hóa đơn.")
INVOICE_JSON = json.dumps({"invoice_no": "0001234", "total_amount": "150000"})

Handler = Callable[[httpx.Request], httpx.Response]


def _chunk(kind: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))


def _png(label: bytes | None = b"SYNTHETIC") -> bytes:
    ihdr = struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0)
    out = b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", ihdr)
    if label is not None:
        out += _chunk(b"tEXt", b"data_class\x00" + label)
    out += _chunk(b"IDAT", zlib.compress(b"\x00\x00\x00\x00")) + _chunk(b"IEND", b"")
    return out


SYNTHETIC = _png()
_KEY = SecretStr(API_KEY)


def _ok_body(text: str = INVOICE_JSON, finish: str = "STOP") -> dict[str, Any]:
    return {"candidates": [{"content": {"parts": [{"text": text}]}, "finishReason": finish}]}


def _extractor(
    handler: Handler,
    *,
    api_key: SecretStr | None = _KEY,
    thinking: bool = False,
    requests: list[httpx.Request] | None = None,
) -> GeminiVisionExtractor:
    def recording(request: httpx.Request) -> httpx.Response:
        if requests is not None:
            requests.append(request)
        return handler(request)

    client = httpx.AsyncClient(transport=httpx.MockTransport(recording))
    return GeminiVisionExtractor(
        client, api_key=api_key, model=MODEL, prompt=PROMPT, timeout=5.0, thinking=thinking
    )


def _respond(status: int, body: dict[str, Any] | None = None) -> Handler:
    return lambda request: httpx.Response(status, json=body if body is not None else {})


async def test_unmarked_image_never_sent() -> None:
    requests: list[httpx.Request] = []
    extractor = _extractor(_respond(200, _ok_body()), requests=requests)

    for image in (_png(label=None), _png(label=b"REAL"), b"not an image"):
        with pytest.raises(NotSyntheticImageError):
            await extractor.extract(image, InvoiceType.HOSPITAL)

    assert requests == []


async def test_missing_api_key_is_not_configured() -> None:
    requests: list[httpx.Request] = []
    extractor = _extractor(_respond(200, _ok_body()), api_key=None, requests=requests)

    with pytest.raises(ExtractorUnavailable) as caught:
        await extractor.extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert caught.value.reason is UnavailableReason.NOT_CONFIGURED
    assert requests == []


@pytest.mark.parametrize(
    ("status", "reason"),
    [
        (429, UnavailableReason.RATE_LIMITED),
        (503, UnavailableReason.SERVER_ERROR),
        (500, UnavailableReason.SERVER_ERROR),
        (401, UnavailableReason.AUTH),
        (403, UnavailableReason.AUTH),
    ],
)
async def test_maps_http_errors(status: int, reason: UnavailableReason) -> None:
    extractor = _extractor(_respond(status))

    with pytest.raises(ExtractorUnavailable) as caught:
        await extractor.extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert caught.value.reason is reason


async def test_maps_timeout_and_connection_errors() -> None:
    def timeout(request: httpx.Request) -> httpx.Response:
        raise httpx.ReadTimeout("slow", request=request)

    def refused(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("refused", request=request)

    with pytest.raises(ExtractorUnavailable) as timed_out:
        await _extractor(timeout).extract(SYNTHETIC, InvoiceType.HOSPITAL)
    with pytest.raises(ExtractorUnavailable) as unreachable:
        await _extractor(refused).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert timed_out.value.reason is UnavailableReason.TIMEOUT
    assert unreachable.value.reason is UnavailableReason.CONNECTION


@pytest.mark.parametrize(
    "body",
    [
        {"promptFeedback": {"blockReason": "SAFETY"}},
        {"candidates": [{"finishReason": "SAFETY"}]},
        {"candidates": [{"finishReason": "PROHIBITED_CONTENT"}]},
        {},
        {"candidates": []},
    ],
)
async def test_blocked_or_empty_candidates_is_blocked(body: dict[str, Any]) -> None:
    extractor = _extractor(_respond(200, body))

    with pytest.raises(ExtractorUnavailable) as caught:
        await extractor.extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert caught.value.reason is UnavailableReason.BLOCKED


async def test_max_tokens_is_unparseable() -> None:
    truncated = '{"invoice_no": "000123'
    extractor = _extractor(_respond(200, _ok_body(truncated, finish="MAX_TOKENS")))

    with pytest.raises(ExtractionUnparseable) as caught:
        await extractor.extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert caught.value.raw_output == truncated


async def test_http_400_is_unparseable_not_fallback(caplog: pytest.LogCaptureFixture) -> None:
    extractor = _extractor(_respond(400, {"error": {"message": "bad schema"}}))

    with caplog.at_level(logging.ERROR), pytest.raises(ExtractionUnparseable):
        await extractor.extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert any(record.levelno == logging.ERROR for record in caplog.records)


async def test_api_key_never_appears_in_exception_text(caplog: pytest.LogCaptureFixture) -> None:
    def leaky(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError(f"cannot reach {request.headers['x-goog-api-key']}", request=request)

    texts: list[str] = []
    handlers: list[Handler] = [leaky, _respond(401), _respond(429), _respond(400), _respond(200, {})]
    with caplog.at_level(logging.DEBUG):
        for handler in handlers:
            with pytest.raises((ExtractorUnavailable, ExtractionUnparseable)) as caught:
                await _extractor(handler).extract(SYNTHETIC, InvoiceType.HOSPITAL)
            texts.append(repr(caught.value) + str(caught.value) + repr(caught.value.__cause__))

    assert not any(API_KEY in text for text in texts)
    assert API_KEY not in caplog.text


async def test_request_uses_schema_and_temperature_zero() -> None:
    requests: list[httpx.Request] = []
    extractor = _extractor(_respond(200, _ok_body()), requests=requests)

    result = await extractor.extract(SYNTHETIC, InvoiceType.HOSPITAL)

    request = requests[0]
    assert request.url.path == f"/v1beta/models/{MODEL}:generateContent"
    assert request.url.query == b""  # khóa không nằm trong URL
    assert request.headers["x-goog-api-key"] == API_KEY
    body = json.loads(request.content)
    config = body["generationConfig"]
    assert config["temperature"] == 0
    assert config["responseMimeType"] == "application/json"
    assert config["responseJsonSchema"] == inline_schema_refs(response_json_schema())
    assert config["thinkingConfig"] == {"thinkingBudget": 0}
    parts = body["contents"][0]["parts"]
    assert parts[0]["inline_data"] == {
        "mime_type": "image/png",
        "data": base64.b64encode(SYNTHETIC).decode("ascii"),
    }
    assert PROMPT.text in parts[1]["text"]
    assert parts[1]["text"].endswith(f"Loại tài liệu: {InvoiceType.HOSPITAL.value}")
    assert result.extractor_id == "gemini"
    assert result.model_version == MODEL
    assert result.prompt_version == "v1"
    assert result.model_digest is None
    assert result.raw_output == INVOICE_JSON
    assert result.extraction.invoice_no == "0001234"


async def test_thinking_enabled_uses_dynamic_budget() -> None:
    requests: list[httpx.Request] = []
    extractor = _extractor(_respond(200, _ok_body()), thinking=True, requests=requests)

    await extractor.extract(SYNTHETIC, InvoiceType.HOSPITAL)

    config = json.loads(requests[0].content)["generationConfig"]
    assert config["thinkingConfig"] == {"thinkingBudget": -1}


async def test_thought_parts_are_ignored() -> None:
    body = {
        "candidates": [
            {
                "content": {"parts": [{"text": "suy nghĩ...", "thought": True}, {"text": INVOICE_JSON}]},
                "finishReason": "STOP",
            }
        ]
    }

    result = await _extractor(_respond(200, body)).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert result.raw_output == INVOICE_JSON


def test_inline_schema_refs_removes_defs_and_refs() -> None:
    schema = response_json_schema()
    assert "$defs" in schema  # bảo đảm test có ý nghĩa: schema thật có $defs

    inlined = inline_schema_refs(schema)

    assert "$defs" not in json.dumps(inlined)
    assert "$ref" not in json.dumps(inlined)
    items = inlined["properties"]["line_items"]["anyOf"][0]["items"]
    assert "description" in items["properties"]


@pytest.mark.parametrize("status", [401, 403])
async def test_auth_errors_are_logged_without_key(status: int, caplog: pytest.LogCaptureFixture) -> None:
    with caplog.at_level(logging.ERROR), pytest.raises(ExtractorUnavailable):
        await _extractor(_respond(status)).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert any(record.levelno == logging.ERROR for record in caplog.records)
    assert API_KEY not in caplog.text


async def test_http_404_is_not_configured_and_logged(caplog: pytest.LogCaptureFixture) -> None:
    with caplog.at_level(logging.ERROR), pytest.raises(ExtractorUnavailable) as caught:
        await _extractor(_respond(404)).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert caught.value.reason is UnavailableReason.NOT_CONFIGURED
    assert any(record.levelno == logging.ERROR for record in caplog.records)


@pytest.mark.parametrize(
    "body",
    [
        {"candidates": [{"finishReason": "OTHER"}]},
        {"candidates": [{"finishReason": "FINISH_REASON_UNSPECIFIED"}]},
        {"candidates": [{"content": {"parts": [{"text": ""}]}, "finishReason": "STOP"}]},
    ],
)
async def test_empty_candidate_content_is_unavailable(body: dict[str, Any]) -> None:
    with pytest.raises(ExtractorUnavailable) as caught:
        await _extractor(_respond(200, body)).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert caught.value.reason is UnavailableReason.BLOCKED


@pytest.mark.parametrize(
    "handler",
    [
        _respond(200, _ok_body('{"invoice_no": "000123', finish="MAX_TOKENS")),
        _respond(200, _ok_body("không phải JSON")),
        _respond(400, {"error": {"message": "bad schema"}}),
    ],
)
async def test_unparseable_carries_extractor_model_and_prompt(handler: Handler) -> None:
    with pytest.raises(ExtractionUnparseable) as caught:
        await _extractor(handler).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    error = caught.value
    assert (error.extractor_id, error.model_version, error.prompt_version) == ("gemini", MODEL, "v1")
    assert error.model_digest is None
    assert error.fallback_reason is None


_USAGE = {"promptTokenCount": 264, "candidatesTokenCount": 80, "thoughtsTokenCount": 20}


async def test_reports_token_usage() -> None:
    body = {**_ok_body(), "usageMetadata": _USAGE}

    result = await _extractor(_respond(200, body)).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert result.usage == TokenUsage(264, 100)


async def test_reports_token_usage_of_truncated_output() -> None:
    """Đầu ra bị cắt vì chạm trần là lần tốn token nhiều nhất, nên vẫn phải được tính."""
    body = {**_ok_body('{"invoice_no": "000123', finish="MAX_TOKENS"), "usageMetadata": _USAGE}

    with pytest.raises(ExtractionUnparseable) as caught:
        await _extractor(_respond(200, body)).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert caught.value.usage == TokenUsage(264, 100)


@pytest.mark.parametrize("metadata", [{}, {"usageMetadata": None}, {"usageMetadata": "x"}])
async def test_works_without_token_usage(metadata: dict[str, Any]) -> None:
    result = await _extractor(_respond(200, {**_ok_body(), **metadata})).extract(
        SYNTHETIC, InvoiceType.HOSPITAL
    )

    assert result.raw_output == INVOICE_JSON
    assert result.usage is None
