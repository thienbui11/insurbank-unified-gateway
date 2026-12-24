"""Port gọi LLM văn bản với đầu ra JSON theo schema (CLAUDE.md của service, ADR-0016).

Hiện thực: Gemini (chỉ dữ liệu `SYNTHETIC`), Ollama local, và chuỗi dự phòng `FallbackChatLLM` nằm
trong `infrastructure/llm`. Port không biết nghiệp vụ: bên gọi (VD `LlmClaimAuditor`) tự che PII, dựng
prompt và kiểm đầu ra.

Hai loại lỗi tách bạch như port vision:
- `ChatUnavailableError`: model không trả lời, được dự phòng sang model local;
- `ChatOutputError`: model trả lời nhưng đầu ra không dùng được, không dự phòng (đổi model để "thử đến khi
  ưng ý" làm mất khả năng kiểm toán).

Thông điệp lỗi không chứa nội dung prompt hay đầu ra.
"""

from collections.abc import Mapping
from dataclasses import dataclass
from typing import Any, Protocol

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.application.ports.vision import UnavailableReason


@dataclass(frozen=True)
class ChatRequest:
    system: str
    user: str
    response_schema: Mapping[str, Any]
    """JSON Schema của đầu ra; adapter ràng buộc sinh theo nó (Ollama `format`, Gemini
    `responseJsonSchema`)."""
    data_class: DataClass
    """Nhãn của dữ liệu gốc: chỉ `SYNTHETIC` mới được gửi lên Gemini."""


@dataclass(frozen=True)
class ChatCompletion:
    text: str
    provider: str
    """`gemini` hoặc `ollama`."""
    model: str
    model_digest: str | None = None
    fallback_reason: str | None = None
    """Lý do không dùng provider chính (`NOT_SYNTHETIC`, `GEMINI_RATE_LIMITED`...), None nếu dùng nó."""
    usage: TokenUsage | None = None
    """Số token model báo, chỉ để đo."""


class ChatUnavailableError(Exception):
    def __init__(self, reason: UnavailableReason, detail: str) -> None:
        super().__init__(f"LLM không khả dụng ({reason}): {detail}")
        self.reason = reason
        self.detail = detail


class ChatOutputError(Exception):
    """Model trả lời nhưng đầu ra không dùng được (bị cắt, HTTP 4xx, rỗng)."""

    def __init__(self, detail: str, usage: TokenUsage | None = None) -> None:
        super().__init__(detail)
        self.usage = usage


class ChatLLMPort(Protocol):
    async def complete_json(self, request: ChatRequest) -> ChatCompletion: ...
