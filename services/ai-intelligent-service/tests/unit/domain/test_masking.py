"""Che PII trong văn bản tự do trước khi gửi LLM (ADR-0016) và trước khi trả ra ngoài AI Service."""

import pytest

from insurbank_ai.domain.pii.masking import mask_pii


@pytest.mark.parametrize(
    ("text", "secret"),
    [
        ("CCCD 079912345678 của bệnh nhân", "079912345678"),
        ("CCCD.099912345678", "099912345678"),
        ("CCCD099912345678", "099912345678"),
        ("BN_099912345678", "099912345678"),
        ("CCCD 099 912 345 678", "099 912 345 678"),
        ("CCCD 099.912.345.678", "099.912.345.678"),
        ("CCCD 0999-1234-5678", "0999-1234-5678"),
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
        "Tạm ứng 500000000 đồng",
        "Tạm ứng 500000000đ",
        "Thanh toán 1200000000 VND",
        "Bảo lãnh 100.090.123.456 đồng",
        "Bảo lãnh 1.000.090.123.456 đồng",
        "Paracetamol 500mg",
    ],
)
def test_keeps_money_dates_and_medical_codes(text: str) -> None:
    assert mask_pii(text) == text


@pytest.mark.parametrize(
    ("known", "printed"),
    [
        ("099912345678", "0 9 9 9 1 2 3 4 5 6 7 8"),
        ("099912345678", "09.99.12.34.56.78"),
        ("0999 1234 5678", "099912/345678"),
        ("012345678", "012 345 678"),
        ("C1234567", "C 1234567"),
        ("c1234567", "C1234567"),
    ],
)
def test_masks_a_known_identity_number_however_it_is_printed(known: str, printed: str) -> None:
    """Model đã đọc được số giấy tờ ở ô riêng thì số đó phải bị che ở mọi ô chữ, dù cách chữ số ra sao."""
    assert mask_pii(f"BN {printed}, phòng 12", known) == "BN [ID_NUMBER], phòng 12"


@pytest.mark.parametrize("known", [None, "", "  ", "12", "-"])
def test_ignores_a_known_number_too_short_to_identify_anyone(known: str | None) -> None:
    assert mask_pii("Phòng 12, 3 ngày", known) == "Phòng 12, 3 ngày"


def test_masking_is_idempotent() -> None:
    once = mask_pii("CCCD 079912345678, ĐT 0901234567")

    assert mask_pii(once) == once
