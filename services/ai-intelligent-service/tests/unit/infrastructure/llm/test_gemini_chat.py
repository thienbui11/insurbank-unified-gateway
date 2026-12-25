"""Adapter chat Gemini: cổng giả lập lớp 2, khóa API chỉ ở header, phân loại lỗi (ADR-0016)."""

import json
from collections.abc import Callable
from typing import Any

import httpx
import pytest
from pydantic import SecretStr

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.chat import (
    ChatOutputError,
    ChatRequest,
    ChatUnavailableError,
)
from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.application.ports.vision import UnavailableReason
from insurbank_ai.infrastructure.llm.gemini_chat import GeminiChatLLM, NotSyntheticDataError

MODEL = "gemini-2.5-flash"
API_KEY = "AIza-super-secret-key-123"
SCHEMA: dict[str, Any] = {
    "type": "object",
    "properties": {"line": {"$ref": "#/$defs/Line"}},
    "required": ["line"],
    "$defs": {"Line": {"type": "object", "properties": {"index": {"type": "integer"}}}},
}
REQUEST = ChatRequest(
    system="Hệ thống.", user="Người dùng.", response_schema=SCHEMA, data_class=DataClass.SYNTHETIC
)

Handler = Callable[[httpx.Request], httpx.Response]
_KEY = SecretStr(API_KEY)


def _ok_body(text: str = '{"line": {"index": 0}}', finish: str = "STOP") -> dict[str, Any]:
    return {"candidates": [{"content": {"parts": [{"text": text}]}, "finishReason": finish}]}


def _llm(
    handler: Handler,
    *,
    api_key: SecretStr | None = _KEY,
    requests: list[httpx.Request] | None = None,
) -> GeminiChatLLM:
    def recording(request: httpx.Request) -> httpx.Response:
        if requests is not None:
            requests.append(request)
        return handler(request)

    client = httpx.AsyncClient(transport=httpx.MockTransport(recording))
    return GeminiChatLLM(client, api_key=api_key, model=MODEL, timeout=5.0, thinking=False)


async def test_unmarked_data_is_never_sent() -> None:
    requests: list[httpx.Request] = []
    llm = _llm(lambda request: httpx.Response(200, json=_ok_body()), requests=requests)

    with pytest.raises(NotSyntheticDataError):
        await llm.complete_json(ChatRequest("s", "u", SCHEMA, DataClass.UNMARKED))

    assert requests == []


async def test_missing_api_key_is_not_configured() -> None:
    llm = _llm(lambda request: httpx.Response(200, json=_ok_body()), api_key=None)

    with pytest.raises(ChatUnavailableError) as caught:
        await llm.complete_json(REQUEST)

    assert caught.value.reason is UnavailableReason.NOT_CONFIGURED


async def test_request_body_has_system_instruction_inlined_schema_and_key_only_in_header() -> None:
    requests: list[httpx.Request] = []
    llm = _llm(lambda request: httpx.Response(200, json=_ok_body()), requests=requests)

    completion = await llm.complete_json(REQUEST)

    request = requests[0]
    assert request.headers["x-goog-api-key"] == API_KEY
    assert API_KEY not in str(request.url)
    body = json.loads(request.content)
    assert body["systemInstruction"] == {"parts": [{"text": "Hệ thống."}]}
    assert body["contents"] == [{"role": "user", "parts": [{"text": "Người dùng."}]}]
    config = body["generationConfig"]
    assert config["temperature"] == 0
    assert config["responseMimeType"] == "application/json"
    assert "$defs" not in json.dumps(config["responseJsonSchema"])
    assert config["responseJsonSchema"]["properties"]["line"]["properties"]["index"] == {"type": "integer"}
    assert config["thinkingConfig"] == {"thinkingBudget": 0}
    assert (completion.provider, completion.model, completion.text) == (
        "gemini",
        MODEL,
        '{"line": {"index": 0}}',
    )


@pytest.mark.parametrize(
    ("status", "reason"),
    [
        (429, UnavailableReason.RATE_LIMITED),
        (401, UnavailableReason.AUTH),
        (404, UnavailableReason.NOT_CONFIGURED),
        (503, UnavailableReason.SERVER_ERROR),
    ],
)
async def test_maps_http_errors_to_unavailable(status: int, reason: UnavailableReason) -> None:
    llm = _llm(lambda request: httpx.Response(status, json={}))

    with pytest.raises(ChatUnavailableError) as caught:
        await llm.complete_json(REQUEST)

    assert caught.value.reason is reason
    assert API_KEY not in str(caught.value)


async def test_timeout_is_unavailable() -> None:
    def slow(request: httpx.Request) -> httpx.Response:
        raise httpx.ReadTimeout("slow")

    with pytest.raises(ChatUnavailableError) as caught:
        await _llm(slow).complete_json(REQUEST)

    assert caught.value.reason is UnavailableReason.TIMEOUT


async def test_blocked_prompt_is_unavailable() -> None:
    llm = _llm(lambda request: httpx.Response(200, json={"promptFeedback": {"blockReason": "SAFETY"}}))

    with pytest.raises(ChatUnavailableError) as caught:
        await llm.complete_json(REQUEST)

    assert caught.value.reason is UnavailableReason.BLOCKED


@pytest.mark.parametrize(
    "handler",
    [
        lambda request: httpx.Response(400, text="bad request echoing Người dùng."),
        lambda request: httpx.Response(200, json=_ok_body('{"line": {"ind', finish="MAX_TOKENS")),
    ],
)
async def test_unusable_output_is_output_error_without_content(handler: Handler) -> None:
    with pytest.raises(ChatOutputError) as caught:
        await _llm(handler).complete_json(REQUEST)

    assert "Người dùng" not in str(caught.value)
    assert '{"line"' not in str(caught.value)


_USAGE = {"promptTokenCount": 264, "candidatesTokenCount": 80, "thoughtsTokenCount": 20}


async def test_reports_token_usage() -> None:
    body = {**_ok_body(), "usageMetadata": _USAGE}

    completion = await _llm(lambda request: httpx.Response(200, json=body)).complete_json(REQUEST)

    assert completion.usage == TokenUsage(264, 100)


async def test_reports_token_usage_of_truncated_output() -> None:
    body = {**_ok_body('{"line": {"ind', finish="MAX_TOKENS"), "usageMetadata": _USAGE}

    with pytest.raises(ChatOutputError) as caught:
        await _llm(lambda request: httpx.Response(200, json=body)).complete_json(REQUEST)

    assert caught.value.usage == TokenUsage(264, 100)


async def test_works_without_token_usage() -> None:
    completion = await _llm(lambda request: httpx.Response(200, json=_ok_body())).complete_json(REQUEST)

    assert completion.text == '{"line": {"index": 0}}'
    assert completion.usage is None
