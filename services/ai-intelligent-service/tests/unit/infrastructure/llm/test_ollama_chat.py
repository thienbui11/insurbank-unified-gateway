"""Adapter chat Ollama, kiểm bằng `httpx.MockTransport`, không cần mạng."""

import json
from collections.abc import Callable
from typing import Any

import httpx
import pytest

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.chat import (
    ChatCompletion,
    ChatOutputError,
    ChatRequest,
    ChatUnavailableError,
)
from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.application.ports.vision import UnavailableReason
from insurbank_ai.infrastructure.llm.ollama_chat import OllamaChatLLM
from insurbank_ai.infrastructure.llm.ollama_model import OllamaModelRejected

MODEL = "qwen3-vl:4b-instruct"
DIGEST = "abc123def456"
SCHEMA: dict[str, Any] = {"type": "object", "properties": {"ok": {"type": "boolean"}}, "required": ["ok"]}
REQUEST = ChatRequest(
    system="Hệ thống.", user="Người dùng.", response_schema=SCHEMA, data_class=DataClass.UNMARKED
)

Handler = Callable[[httpx.Request], httpx.Response]


def _router(chat: Handler, capabilities: list[str] | None = None) -> Handler:
    caps = ["completion"] if capabilities is None else capabilities

    def handle(request: httpx.Request) -> httpx.Response:
        if request.url.path == "/api/show":
            return httpx.Response(200, json={"capabilities": caps})
        if request.url.path == "/api/tags":
            return httpx.Response(200, json={"models": [{"name": MODEL, "model": MODEL, "digest": DIGEST}]})
        if request.url.path == "/api/chat":
            return chat(request)
        return httpx.Response(404)

    return handle


def _ok(request: httpx.Request) -> httpx.Response:
    return httpx.Response(200, json={"message": {"content": '{"ok": true}'}, "done_reason": "stop"})


def _llm(handler: Handler, digest: str | None = None) -> OllamaChatLLM:
    client = httpx.AsyncClient(transport=httpx.MockTransport(handler), base_url="http://ollama.test")
    return OllamaChatLLM(client, model=MODEL, digest=digest, timeout=5.0, num_predict=1024)


async def test_request_body_sends_system_and_user_with_schema_and_no_thinking() -> None:
    seen: list[dict[str, Any]] = []

    def chat(request: httpx.Request) -> httpx.Response:
        seen.append(json.loads(request.content))
        return _ok(request)

    llm = _llm(_router(chat))
    await llm.check_ready()
    await llm.complete_json(REQUEST)

    body = seen[0]
    assert body["model"] == MODEL
    assert body["messages"] == [
        {"role": "system", "content": "Hệ thống."},
        {"role": "user", "content": "Người dùng."},
    ]
    assert body["format"] == SCHEMA
    assert body["think"] is False
    assert body["stream"] is False
    assert body["options"] == {"temperature": 0, "num_ctx": 16384, "num_predict": 1024}


async def test_completion_records_provider_model_and_digest() -> None:
    llm = _llm(_router(_ok), digest=f"sha256:{DIGEST}")
    await llm.check_ready()

    completion = await llm.complete_json(REQUEST)

    assert completion.text == '{"ok": true}'
    assert completion.provider == "ollama"
    assert completion.model == MODEL
    assert completion.model_digest == DIGEST
    assert completion.fallback_reason is None


async def test_rejects_thinking_model_at_startup() -> None:
    llm = _llm(_router(_ok, capabilities=["completion", "thinking"]))

    with pytest.raises(OllamaModelRejected, match="chat"):
        await llm.check_ready()


async def test_model_not_ready_is_not_configured() -> None:
    llm = _llm(lambda request: httpx.Response(404, json={"error": "model not found"}))
    await llm.check_ready()

    with pytest.raises(ChatUnavailableError) as caught:
        await llm.complete_json(REQUEST)

    assert caught.value.reason is UnavailableReason.NOT_CONFIGURED


@pytest.mark.parametrize(
    ("handler", "reason"),
    [
        (lambda request: httpx.Response(429), UnavailableReason.RATE_LIMITED),
        (lambda request: httpx.Response(503), UnavailableReason.SERVER_ERROR),
        (lambda request: (_ for _ in ()).throw(httpx.ReadTimeout("slow")), UnavailableReason.TIMEOUT),
        (lambda request: (_ for _ in ()).throw(httpx.ConnectError("down")), UnavailableReason.CONNECTION),
    ],
)
async def test_maps_unavailable_errors(handler: Handler, reason: UnavailableReason) -> None:
    llm = _llm(_router(handler))
    await llm.check_ready()

    with pytest.raises(ChatUnavailableError) as caught:
        await llm.complete_json(REQUEST)

    assert caught.value.reason is reason


@pytest.mark.parametrize(
    "handler",
    [
        lambda request: httpx.Response(400, text="bad request echoing Người dùng."),
        lambda request: httpx.Response(200, json={"message": {"content": '{"ok"'}, "done_reason": "length"}),
        lambda request: httpx.Response(200, json={"message": {"content": "  "}, "done_reason": "stop"}),
        lambda request: httpx.Response(200, text="not json"),
    ],
)
async def test_unusable_output_is_output_error_without_content(handler: Handler) -> None:
    llm = _llm(_router(handler))
    await llm.check_ready()

    with pytest.raises(ChatOutputError) as caught:
        await llm.complete_json(REQUEST)

    assert "Người dùng" not in str(caught.value)
    assert '{"ok"' not in str(caught.value)


async def _complete(content: str, done_reason: str, **counts: Any) -> ChatCompletion:
    body = {"message": {"content": content}, "done_reason": done_reason, **counts}
    llm = _llm(_router(lambda request: httpx.Response(200, json=body)))
    await llm.check_ready()
    return await llm.complete_json(REQUEST)


async def test_reports_token_usage() -> None:
    completion = await _complete('{"ok": true}', "stop", prompt_eval_count=26, eval_count=298)

    assert completion.usage == TokenUsage(26, 298)


@pytest.mark.parametrize(("content", "done_reason"), [('{"ok"', "length"), ("  ", "stop")])
async def test_reports_token_usage_of_unusable_output(content: str, done_reason: str) -> None:
    with pytest.raises(ChatOutputError) as caught:
        await _complete(content, done_reason, prompt_eval_count=26, eval_count=1024)

    assert caught.value.usage == TokenUsage(26, 1024)


async def test_works_without_token_usage() -> None:
    completion = await _complete('{"ok": true}', "stop")

    assert completion.text == '{"ok": true}'
    assert completion.usage is None
