"""Chuỗi dự phòng chat: Gemini chỉ cho dữ liệu SYNTHETIC, dự phòng chỉ khi không khả dụng (ADR-0016)."""

import pytest

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.chat import (
    ChatCompletion,
    ChatOutputError,
    ChatRequest,
    ChatUnavailableError,
)
from insurbank_ai.application.ports.vision import UnavailableReason
from insurbank_ai.infrastructure.llm.fallback import FallbackChatLLM


class _FakeChat:
    def __init__(self, provider: str, error: Exception | None = None) -> None:
        self.provider = provider
        self.error = error
        self.calls = 0
        self.ready_checks = 0

    async def check_ready(self) -> None:
        self.ready_checks += 1

    async def complete_json(self, request: ChatRequest) -> ChatCompletion:
        self.calls += 1
        if self.error is not None:
            raise self.error
        return ChatCompletion(text="{}", provider=self.provider, model=f"{self.provider}-model")


def _request(data_class: DataClass) -> ChatRequest:
    return ChatRequest(system="s", user="u", response_schema={}, data_class=data_class)


async def test_synthetic_data_goes_to_primary() -> None:
    primary, local = _FakeChat("gemini"), _FakeChat("ollama")

    completion = await FallbackChatLLM(primary, local).complete_json(_request(DataClass.SYNTHETIC))

    assert (completion.provider, completion.fallback_reason) == ("gemini", None)
    assert local.calls == 0


async def test_unmarked_data_never_reaches_primary() -> None:
    primary, local = _FakeChat("gemini"), _FakeChat("ollama")

    completion = await FallbackChatLLM(primary, local).complete_json(_request(DataClass.UNMARKED))

    assert (completion.provider, completion.fallback_reason) == ("ollama", "NOT_SYNTHETIC")
    assert primary.calls == 0


async def test_unavailable_primary_falls_back_with_reason() -> None:
    primary = _FakeChat("gemini", ChatUnavailableError(UnavailableReason.RATE_LIMITED, "HTTP 429"))
    local = _FakeChat("ollama")

    completion = await FallbackChatLLM(primary, local).complete_json(_request(DataClass.SYNTHETIC))

    assert (completion.provider, completion.fallback_reason) == ("ollama", "GEMINI_RATE_LIMITED")


async def test_bad_primary_output_is_not_retried_on_local() -> None:
    primary, local = _FakeChat("gemini", ChatOutputError("bị cắt")), _FakeChat("ollama")

    with pytest.raises(ChatOutputError):
        await FallbackChatLLM(primary, local).complete_json(_request(DataClass.SYNTHETIC))

    assert local.calls == 0


async def test_without_primary_uses_local_without_reason() -> None:
    local = _FakeChat("ollama")

    completion = await FallbackChatLLM(None, local).complete_json(_request(DataClass.UNMARKED))

    assert (completion.provider, completion.fallback_reason) == ("ollama", None)


async def test_check_ready_checks_local_model() -> None:
    local = _FakeChat("ollama")

    await FallbackChatLLM(_FakeChat("gemini"), local).check_ready()

    assert local.ready_checks == 1


async def test_reports_fallback_reason_even_when_local_fails() -> None:
    """Gemini hết hạn mức và Ollama cũng chết là lúc cần thấy nhất."""
    reasons: list[str] = []
    primary = _FakeChat("gemini", ChatUnavailableError(UnavailableReason.RATE_LIMITED, "HTTP 429"))
    local = _FakeChat("ollama", ChatUnavailableError(UnavailableReason.CONNECTION, "x"))

    with pytest.raises(ChatUnavailableError):
        await FallbackChatLLM(primary, local, reasons.append).complete_json(_request(DataClass.SYNTHETIC))

    assert reasons == ["GEMINI_RATE_LIMITED"]


async def test_reports_unmarked_data_as_fallback() -> None:
    reasons: list[str] = []
    chain = FallbackChatLLM(_FakeChat("gemini"), _FakeChat("ollama"), reasons.append)

    await chain.complete_json(_request(DataClass.UNMARKED))

    assert reasons == ["NOT_SYNTHETIC"]


async def test_does_not_report_when_there_was_no_switch() -> None:
    reasons: list[str] = []

    await FallbackChatLLM(_FakeChat("gemini"), _FakeChat("ollama"), reasons.append).complete_json(
        _request(DataClass.SYNTHETIC)
    )
    await FallbackChatLLM(None, _FakeChat("ollama"), reasons.append).complete_json(
        _request(DataClass.UNMARKED)
    )

    assert reasons == []
