"""Số liệu lời gọi model: chuỗi có sẵn bằng 0, và lỗi ghi số liệu không ra khỏi `LlmMetrics`."""

import logging

import pytest
from prometheus_client import CollectorRegistry, Counter, Histogram, generate_latest

from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.infrastructure.llm.metrics import CallOutcome, LlmMetrics, Operation, Provider

VISION_OLLAMA = {"operation": "vision", "provider": "ollama"}


def _lines(registry: CollectorRegistry, name: str) -> list[str]:
    return [x for x in generate_latest(registry).decode().splitlines() if x.startswith(name + "{")]


def test_every_series_exists_at_zero() -> None:
    registry = CollectorRegistry()

    LlmMetrics(registry)

    calls = _lines(registry, "ai_llm_request_duration_seconds_count")
    fallbacks = _lines(registry, "ai_llm_fallbacks_total")
    tokens = _lines(registry, "ai_llm_tokens_total")
    assert (len(calls), len(fallbacks), len(tokens)) == (20, 10, 8)
    assert all(line.endswith(" 0.0") for line in (*calls, *fallbacks, *tokens))


def test_buckets_cover_a_slow_cpu_run() -> None:
    """OCR trên CPU từng mất 569 giây: mốc cuối phải đủ xa, nếu không p95 bị ghim ở mốc cuối."""
    registry = CollectorRegistry()
    LlmMetrics(registry).record_call(Operation.VISION, Provider.OLLAMA, CallOutcome.OK, 569, None)

    labels = {**VISION_OLLAMA, "outcome": "ok"}
    name = "ai_llm_request_duration_seconds_bucket"
    assert registry.get_sample_value(name, {**labels, "le": "300.0"}) == 0
    assert registry.get_sample_value(name, {**labels, "le": "600.0"}) == 1
    assert registry.get_sample_value(name, {**labels, "le": "1200.0"}) == 1


def test_counts_only_known_token_numbers() -> None:
    registry = CollectorRegistry()
    metrics = LlmMetrics(registry)

    metrics.record_call(Operation.VISION, Provider.OLLAMA, CallOutcome.OK, 1, TokenUsage(26, None))
    metrics.record_call(Operation.VISION, Provider.OLLAMA, CallOutcome.OK, 1, TokenUsage(4, 298))
    metrics.record_call(Operation.VISION, Provider.OLLAMA, CallOutcome.OK, 1, None)

    assert registry.get_sample_value("ai_llm_tokens_total", {**VISION_OLLAMA, "kind": "input"}) == 30
    assert registry.get_sample_value("ai_llm_tokens_total", {**VISION_OLLAMA, "kind": "output"}) == 298


def test_recording_never_raises(monkeypatch: pytest.MonkeyPatch, caplog: pytest.LogCaptureFixture) -> None:
    metrics = LlmMetrics(CollectorRegistry())

    def broken(*args: object, **kwargs: object) -> None:
        raise RuntimeError("chi tiết nội bộ")

    monkeypatch.setattr(Histogram, "observe", broken)
    monkeypatch.setattr(Counter, "inc", broken)

    with caplog.at_level(logging.WARNING):
        metrics.record_call(Operation.CHAT, Provider.GEMINI, CallOutcome.OK, 1, None)
        metrics.record_fallback(Operation.CHAT, "GEMINI_AUTH")

    assert caplog.text.count("RuntimeError") == 2
    assert "chi tiết nội bộ" not in caplog.text
