"""Đọc số token từ phản hồi model: thiếu hoặc sai dạng thì bỏ qua, không bao giờ làm hỏng lời gọi."""

from typing import Any

import pytest

from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.infrastructure.llm.usage import gemini_usage, ollama_usage


def _gemini(**counts: Any) -> dict[str, Any]:
    return {"candidates": [], "usageMetadata": counts}


def test_gemini_counts_thinking_as_output() -> None:
    payload = _gemini(promptTokenCount=264, candidatesTokenCount=80, thoughtsTokenCount=20)

    assert gemini_usage(payload) == TokenUsage(input_tokens=264, output_tokens=100)


def test_gemini_without_thinking() -> None:
    assert gemini_usage(_gemini(promptTokenCount=264, candidatesTokenCount=80)) == TokenUsage(264, 80)


def test_gemini_that_only_thought_still_counts_output() -> None:
    """Chạm trần token lúc còn đang suy nghĩ: không có `candidatesTokenCount`."""
    assert gemini_usage(_gemini(promptTokenCount=264, thoughtsTokenCount=2048)) == TokenUsage(264, 2048)


def test_ollama_reads_eval_counts() -> None:
    assert ollama_usage({"prompt_eval_count": 26, "eval_count": 298}) == TokenUsage(26, 298)


def test_missing_counts_are_none() -> None:
    assert gemini_usage({}) is None
    assert gemini_usage({"usageMetadata": None}) is None
    assert gemini_usage({"usageMetadata": "x"}) is None
    assert ollama_usage({}) is None
    assert ollama_usage({"eval_count": 298}) == TokenUsage(None, 298)


@pytest.mark.parametrize("value", [-1, 1.5, "26", True, [], None])
def test_ignores_values_that_are_not_counts(value: Any) -> None:
    assert ollama_usage({"prompt_eval_count": value, "eval_count": 298}) == TokenUsage(None, 298)
    assert gemini_usage(_gemini(promptTokenCount=value, candidatesTokenCount=80)) == TokenUsage(None, 80)
