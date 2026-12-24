"""`GET /metrics`: Prometheus đọc được, không cần token, mỗi ứng dụng có số liệu riêng."""

import httpx
from fastapi import FastAPI
from fastapi.testclient import TestClient
from prometheus_client.parser import text_string_to_metric_families

from insurbank_ai.core.config import Settings, VisionProvider
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.llm.factory import build_vision_extractor
from insurbank_ai.infrastructure.llm.metrics import CallOutcome, LlmMetrics, Operation, Provider
from insurbank_ai.main import create_app

_OK_CALLS = 'ai_llm_request_duration_seconds_count{operation="vision",outcome="ok",provider="ollama"}'


def _scrape(app: FastAPI) -> str:
    response = TestClient(app).get("/metrics")
    assert response.status_code == 200
    return response.text


def test_metrics_needs_no_token() -> None:
    response = TestClient(create_app(Settings(_env_file=None))).get("/metrics")

    assert response.status_code == 200
    # Prometheus 3 từ chối cả lần scrape khi không nhận ra Content-Type.
    assert response.headers["Content-Type"] == "text/plain; version=1.0.0; charset=utf-8"
    assert "ai_llm_tokens_total{" in response.text
    assert "python_info{" in response.text


def test_two_apps_do_not_share_metrics() -> None:
    first, second = create_app(Settings(_env_file=None)), create_app(Settings(_env_file=None))
    metrics: LlmMetrics = first.state.llm_metrics

    metrics.record_call(Operation.VISION, Provider.OLLAMA, CallOutcome.OK, 1, None)

    assert f"{_OK_CALLS} 1.0" in _scrape(first)
    assert f"{_OK_CALLS} 0.0" in _scrape(second)


async def test_model_call_shows_up_in_metrics() -> None:
    settings = Settings(vision_provider=VisionProvider.OLLAMA, _env_file=None)
    app = create_app(settings)

    def ollama(request: httpx.Request) -> httpx.Response:
        body: dict[str, object] = {
            "/api/show": {"capabilities": ["completion", "vision"]},
            "/api/tags": {"models": []},
            "/api/chat": {
                "message": {"content": '{"invoice_number": "1"}'},
                "done_reason": "stop",
                "prompt_eval_count": 26,
                "eval_count": 298,
            },
        }[request.url.path]
        return httpx.Response(200, json=body)

    async with httpx.AsyncClient(
        transport=httpx.MockTransport(ollama), base_url="http://ollama.test"
    ) as client:
        extractor = build_vision_extractor(settings, client, app.state.llm_metrics)
        await extractor.extract(b"img", InvoiceType.HOSPITAL)

    scrape = _scrape(app)
    assert f"{_OK_CALLS} 1.0" in scrape
    assert 'ai_llm_tokens_total{kind="output",operation="vision",provider="ollama"} 298.0' in scrape


def test_metrics_has_no_free_text_labels() -> None:
    """Nhãn lạ là đường lộ định danh, và mỗi giá trị mới là một chuỗi số liệu mới."""
    labels = {
        label
        for family in text_string_to_metric_families(_scrape(create_app(Settings(_env_file=None))))
        for sample in family.samples
        if sample.name.startswith("ai_")
        for label in sample.labels
    }

    assert labels == {"operation", "provider", "outcome", "reason", "kind", "le"}
