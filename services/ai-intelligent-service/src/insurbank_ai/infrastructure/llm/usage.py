"""Đọc số token từ phản hồi của Gemini và Ollama.

Số liệu này chỉ để đo, nên phản hồi thiếu trường hay sai kiểu thì trả `None`, không bao giờ ném lỗi:
đọc được hóa đơn mà hỏng vì đếm token là đánh đổi sai.
"""

from collections.abc import Mapping
from typing import Any

from insurbank_ai.application.ports.usage import TokenUsage


def gemini_usage(payload: Mapping[str, Any]) -> TokenUsage | None:
    metadata = payload.get("usageMetadata")
    if not isinstance(metadata, Mapping):
        return None
    answer = _count(metadata.get("candidatesTokenCount"))
    thoughts = _count(metadata.get("thoughtsTokenCount"))
    output = None if answer is None and thoughts is None else (answer or 0) + (thoughts or 0)
    return _usage(_count(metadata.get("promptTokenCount")), output)


def ollama_usage(payload: Mapping[str, Any]) -> TokenUsage | None:
    return _usage(_count(payload.get("prompt_eval_count")), _count(payload.get("eval_count")))


def _usage(input_tokens: int | None, output_tokens: int | None) -> TokenUsage | None:
    if input_tokens is None and output_tokens is None:
        return None
    return TokenUsage(input_tokens, output_tokens)


def _count(value: object) -> int | None:
    # `bool` là lớp con của `int`.
    if isinstance(value, bool) or not isinstance(value, int) or value < 0:
        return None
    return value
