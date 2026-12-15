"""Che PII trong văn bản tự do trước khi gửi LLM (ADR-0016, thiết kế tuần 8, mục 7)."""

import pytest

from insurbank_ai.infrastructure.pii.masking import mask_pii


@pytest.mark.parametrize(
    ("text", "secret"),
    [
        ("CCCD 079912345678 của bệnh nhân", "079912345678"),
        ("Chuyển khoản STK 1903456789012 Techcombank", "1903456789012"),
        ("Liên hệ 0901234567", "0901234567"),
        ("Liên hệ 0901 234 567", "0901 234 567"),
        ("Liên hệ 090.123.4567", "090.123.4567"),
        ("Gọi +84 901 234 567", "+84 901 234 567"),
        ("Email nguyen.van.a@example.com nhé", "nguyen.van.a@example.com"),
    ],
)
def test_masks_identity_numbers_accounts_phones_and_emails(text: str, secret: str) -> None:
    masked = mask_pii(text)

    assert secret not in masked
    assert "[" in masked


@pytest.mark.parametrize(
    "text",
    [
        "Tổng 21.838.000 đồng",
        "Hạn mức 1.000.000.000 đồng",
        "J02.9 Viêm họng cấp",
        "Ceftriaxone 1g x 10 lọ, 145.000/lọ",
        "Ngày 03/11/2026",
        "Paracetamol 500mg",
    ],
)
def test_keeps_money_dates_and_medical_codes(text: str) -> None:
    assert mask_pii(text) == text


def test_masking_is_idempotent() -> None:
    once = mask_pii("CCCD 079912345678, ĐT 0901234567")

    assert mask_pii(once) == once
