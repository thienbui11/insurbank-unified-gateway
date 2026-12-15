"""Adapter embedding Ollama, kiểm bằng `httpx.MockTransport`, không cần mạng."""

import json
from collections.abc import Callable
from typing import Any

import httpx
import pytest

from insurbank_ai.application.ports.embeddings import EmbeddingUnavailableError
from insurbank_ai.infrastructure.llm.ollama_embedder import OllamaEmbedder

MODEL = "bge-m3"
DIMS = 4

Handler = Callable[[httpx.Request], httpx.Response]


def _embedder(handler: Handler) -> OllamaEmbedder:
    client = httpx.AsyncClient(transport=httpx.MockTransport(handler), base_url="http://ollama.test")
    return OllamaEmbedder(client, model=MODEL, dimensions=DIMS, timeout=5.0)


def _vectors(n: int, dims: int = DIMS) -> list[list[float]]:
    return [[float(i)] + [0.5] * (dims - 1) for i in range(n)]


async def test_sends_all_texts_in_one_request_with_truncation() -> None:
    seen: list[dict[str, Any]] = []

    def handle(request: httpx.Request) -> httpx.Response:
        seen.append({"path": request.url.path, "body": json.loads(request.content)})
        return httpx.Response(200, json={"model": MODEL, "embeddings": _vectors(2)})

    vectors = await _embedder(handle).embed(["tiền giường", "thuốc ngoài danh mục"])

    assert seen == [
        {
            "path": "/api/embed",
            "body": {"model": MODEL, "input": ["tiền giường", "thuốc ngoài danh mục"], "truncate": True},
        }
    ]
    assert vectors == [(0.0, 0.5, 0.5, 0.5), (1.0, 0.5, 0.5, 0.5)]


async def test_model_name_is_exposed_for_storage() -> None:
    assert _embedder(lambda r: httpx.Response(500)).model == MODEL


async def test_empty_input_makes_no_request() -> None:
    def handle(request: httpx.Request) -> httpx.Response:
        raise AssertionError("không được gọi Ollama")

    assert await _embedder(handle).embed([]) == []


@pytest.mark.parametrize(
    ("payload", "why"),
    [
        ({"embeddings": _vectors(1)}, "thiếu vector"),
        ({"embeddings": _vectors(2, dims=3)}, "sai số chiều"),
        ({"embeddings": [[0.1, 0.2, "x", 0.4], [0.1, 0.2, 0.3, 0.4]]}, "phần tử không phải số"),
        ({"embeddings": [[0.1, 0.2, float("nan"), 0.4], [0.1, 0.2, 0.3, 0.4]]}, "NaN"),
        ({"embeddings": [[True, 0.2, 0.3, 0.4], [0.1, 0.2, 0.3, 0.4]]}, "bool không phải số"),
        ({}, "thiếu khóa embeddings"),
    ],
)
async def test_malformed_output_is_rejected_not_stored(payload: dict[str, Any], why: str) -> None:
    def handle(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, content=json.dumps(payload, allow_nan=True).encode())

    with pytest.raises(EmbeddingUnavailableError) as info:
        await _embedder(handle).embed(["a", "b"])
    assert info.value.reason == "BAD_OUTPUT", why


async def test_non_json_response_is_bad_output() -> None:
    with pytest.raises(EmbeddingUnavailableError) as info:
        await _embedder(lambda r: httpx.Response(200, text="not json")).embed(["a"])
    assert info.value.reason == "BAD_OUTPUT"


@pytest.mark.parametrize(
    ("status", "reason"),
    [(404, "NOT_CONFIGURED"), (429, "RATE_LIMITED"), (500, "SERVER_ERROR"), (503, "SERVER_ERROR")],
)
async def test_http_errors_map_to_unavailable_reasons(status: int, reason: str) -> None:
    with pytest.raises(EmbeddingUnavailableError) as info:
        await _embedder(lambda r: httpx.Response(status, json={"error": "model not found"})).embed(["a"])
    assert info.value.reason == reason


@pytest.mark.parametrize(
    ("exc", "reason"),
    [(httpx.ReadTimeout("slow"), "TIMEOUT"), (httpx.ConnectError("refused"), "CONNECTION")],
)
async def test_transport_errors_map_to_unavailable_reasons(exc: Exception, reason: str) -> None:
    def handle(request: httpx.Request) -> httpx.Response:
        raise exc

    with pytest.raises(EmbeddingUnavailableError) as info:
        await _embedder(handle).embed(["a"])
    assert info.value.reason == reason


async def test_error_message_never_contains_input_text() -> None:
    personal = "Nguyễn Văn A 0901234567"
    with pytest.raises(EmbeddingUnavailableError) as info:
        await _embedder(lambda r: httpx.Response(200, json={"embeddings": []})).embed([personal])
    assert personal not in str(info.value)
