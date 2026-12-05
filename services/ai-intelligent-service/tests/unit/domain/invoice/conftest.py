"""Hóa đơn sạch dựng tay cho test bộ kiểm tra. Mọi tên, MST, biển số đều hư cấu (GĐ-1)."""

from datetime import date
from decimal import Decimal

import pytest

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType, LineItem, VatRate


def _line(description: str, quantity: int, unit_price: int, rate: VatRate) -> LineItem:
    return LineItem(
        description=description,
        unit="lần",
        quantity=Decimal(quantity),
        unit_price=Decimal(unit_price),
        amount=Decimal(quantity * unit_price),
        vat_rate=rate,
    )


@pytest.fixture
def clean_hospital() -> InvoiceExtraction:
    """Số liệu của ca H1: 5 dòng, không chịu thuế, tổng 21.838.000."""
    return InvoiceExtraction(
        invoice_type=InvoiceType.HOSPITAL,
        invoice_symbol="2C26TAP",
        invoice_no="00012873",
        issue_date=date(2026, 10, 5),
        lookup_code="AP2026-7KQ9X1",
        seller_name="Bệnh viện Đa khoa An Phúc",
        seller_tax_code="0319876543",
        buyer_name="Nguyễn Minh Anh",
        service_start=date(2026, 10, 2),
        service_end=date(2026, 10, 5),
        diagnosis_or_damage="K35.8 Viêm ruột thừa cấp",
        line_items=(
            _line("Giường bệnh thường", 3, 1_500_000, VatRate.KCT),
            _line("Phẫu thuật nội soi cắt ruột thừa", 1, 13_500_000, VatRate.KCT),
            _line("Chụp CT ổ bụng có cản quang", 1, 2_400_000, VatRate.KCT),
            _line("Ceftriaxone 1g", 6, 48_000, VatRate.KCT),
            _line("Xét nghiệm máu, sinh hóa", 1, 1_150_000, VatRate.KCT),
        ),
        subtotal=Decimal(21_838_000),
        vat_amount=Decimal(0),
        total_amount=Decimal(21_838_000),
        amount_in_words="Hai mươi mốt triệu tám trăm ba mươi tám nghìn đồng",
        currency="VND",
    )


@pytest.fixture
def clean_garage() -> InvoiceExtraction:
    """Garage, thuế 10%: 12.400.000 + 1.240.000 = 13.640.000."""
    return InvoiceExtraction(
        invoice_type=InvoiceType.GARAGE,
        invoice_symbol="1C26TGL",
        invoice_no="00004521",
        issue_date=date(2026, 11, 8),
        seller_name="Garage Ô tô Liên Phát",
        seller_tax_code="0318765432",
        buyer_name="Trần Quốc Bảo",
        service_start=date(2026, 11, 4),
        service_end=date(2026, 11, 7),
        diagnosis_or_damage="Va chạm phía trước",
        plate_number="51K-234.56",
        line_items=(
            _line("Đèn pha trái Vios", 1, 6_800_000, VatRate.TEN),
            _line("Cản trước Vios", 1, 4_200_000, VatRate.TEN),
            _line("Công thay thế", 4, 350_000, VatRate.TEN),
        ),
        subtotal=Decimal(12_400_000),
        vat_amount=Decimal(1_240_000),
        total_amount=Decimal(13_640_000),
        amount_in_words="Mười ba triệu sáu trăm bốn mươi nghìn đồng",
        currency="VND",
    )


@pytest.fixture
def clean_handwritten_slip() -> InvoiceExtraction:
    """Phiếu sửa chữa viết tay kiểu ca M3: không ký hiệu, không MST, không thuế."""
    return InvoiceExtraction(
        invoice_type=InvoiceType.REPAIR_SLIP_HANDWRITTEN,
        seller_name="Garage Hòa Bình",
        plate_number="51K-284.56",
        line_items=(
            LineItem(description="Đèn pha", quantity=Decimal(1), amount=Decimal(14_500_000)),
            LineItem(description="Cản trước", quantity=Decimal(1), amount=Decimal(9_500_000)),
            LineItem(description="Sơn", quantity=Decimal(1), amount=Decimal(4_000_000)),
        ),
        total_amount=Decimal(28_000_000),
    )
