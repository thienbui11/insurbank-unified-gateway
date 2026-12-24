"""Số token model báo đã dùng cho một lời gọi. Chỉ để đo, không tham gia vào quyết định nghiệp vụ nào."""

from dataclasses import dataclass


@dataclass(frozen=True)
class TokenUsage:
    """Trường nào model không báo thì là `None`, không đoán."""

    input_tokens: int | None
    output_tokens: int | None
    """Gồm cả token suy nghĩ của Gemini: chúng được sinh ra và tính vào hạn mức như token trả lời."""
