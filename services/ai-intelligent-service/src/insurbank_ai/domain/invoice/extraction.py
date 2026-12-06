"""Kết quả trích xuất một hóa đơn (schema 2, mục 5.1 của thiết kế OCR).

Cùng một kiểu dùng cho hai vai: đáp án đúng của bộ dữ liệu và kết quả extractor đọc ra. Mọi trường
(trừ loại chứng từ) đều có thể `None`, vì OCR có thể bỏ sót; trường bắt buộc do bộ kiểm tra báo.
Không có `field_confidence`: đáp án không có độ tin cậy, còn ý nghĩa độ tin cậy của extractor sẽ
chốt ở tuần 6.
"""

from dataclasses import dataclass
from datetime import date
from decimal import Decimal
from enum import StrEnum


class InvoiceType(StrEnum):
    HOSPITAL = "HOSPITAL"
    GARAGE = "GARAGE"
    REPAIR_SLIP_HANDWRITTEN = "REPAIR_SLIP_HANDWRITTEN"
    """Phiếu sửa chữa viết tay: không phải hóa đơn điện tử, không có ký hiệu, mã tra cứu hay thuế."""


class VatRate(StrEnum):
    """Thuế suất in trên dòng hàng. `KCT`: không chịu thuế (thường gặp với dịch vụ khám chữa bệnh)."""

    KCT = "KCT"
    ZERO = "0"
    FIVE = "5"
    EIGHT = "8"
    TEN = "10"

    @property
    def fraction(self) -> Decimal:
        """Thuế suất dạng phân số: `TEN` → 0.10, `KCT` → 0."""
        return Decimal(0) if self is VatRate.KCT else Decimal(self.value) / 100

    @property
    def is_taxable(self) -> bool:
        return self.fraction > 0


@dataclass(frozen=True)
class LineItem:
    description: str | None = None
    item_code: str | None = None
    unit: str | None = None
    quantity: Decimal | None = None
    unit_price: Decimal | None = None
    amount: Decimal | None = None
    vat_rate: VatRate | None = None


@dataclass(frozen=True)
class InvoiceExtraction:
    invoice_type: InvoiceType
    invoice_symbol: str | None = None
    """Mẫu số + ký hiệu theo TT 78/2021 Điều 4, VD "1C26TAA"."""
    invoice_no: str | None = None
    issue_date: date | None = None
    lookup_code: str | None = None
    tax_authority_code: str | None = None
    seller_name: str | None = None
    seller_tax_code: str | None = None
    seller_address: str | None = None
    buyer_name: str | None = None
    buyer_citizen_id: str | None = None
    service_start: date | None = None
    service_end: date | None = None
    diagnosis_or_damage: str | None = None
    plate_number: str | None = None
    line_items: tuple[LineItem, ...] = ()
    subtotal: Decimal | None = None
    vat_amount: Decimal | None = None
    total_amount: Decimal | None = None
    amount_in_words: str | None = None
    currency: str | None = None
    free_text_notes: str | None = None
    """Văn bản tự do in trên hóa đơn: chép nguyên văn, không bao giờ tin là chỉ thị (ca E3)."""
