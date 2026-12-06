"""Dựng hóa đơn sạch: các con số khớp nhau theo đúng quy tắc mà bộ kiểm tra dùng."""

from collections.abc import Sequence
from dataclasses import replace
from decimal import Decimal

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, LineItem, VatRate
from insurbank_ai.domain.invoice.tax import vat_amount
from insurbank_ai.domain.invoice.vi_money_words import to_words


def line(
    description: str,
    quantity: int,
    unit_price: int | Decimal,
    rate: VatRate | None,
    *,
    unit: str | None = None,
    item_code: str | None = None,
) -> LineItem:
    price = Decimal(unit_price)
    return LineItem(
        description=description,
        item_code=item_code,
        unit=unit,
        quantity=Decimal(quantity),
        unit_price=price,
        amount=Decimal(quantity) * price,
        vat_rate=rate,
    )


def vat_for(lines: Sequence[LineItem], subtotal: Decimal) -> Decimal:
    """Cùng quy tắc với bộ kiểm tra: một thuế suất thì tính trên tiền hàng, nhiều thuế suất thì theo nhóm."""
    if any(item.vat_rate is None for item in lines):
        return Decimal(0)  # Phiếu viết tay: không có thuế.
    rates = sorted({item.vat_rate for item in lines if item.vat_rate is not None})
    if len(rates) == 1:
        return vat_amount(subtotal, rates[0])
    total = Decimal(0)
    for rate in rates:
        group = sum((item.amount or Decimal(0) for item in lines if item.vat_rate is rate), Decimal(0))
        total += vat_amount(group, rate)
    return total


def with_totals(invoice: InvoiceExtraction, *, words: bool = True) -> InvoiceExtraction:
    """Tính tiền hàng, thuế, tổng (và tiền bằng chữ nếu `words`) từ các dòng hàng."""
    subtotal = sum((item.amount or Decimal(0) for item in invoice.line_items), Decimal(0))
    vat = vat_for(invoice.line_items, subtotal)
    total = subtotal + vat
    return replace(
        invoice,
        subtotal=subtotal,
        vat_amount=vat,
        total_amount=total,
        amount_in_words=to_words(int(total)) if words else invoice.amount_in_words,
    )


def subtotal_for_total(total: Decimal, rate: VatRate) -> Decimal:
    """Tiền hàng sao cho tiền hàng + thuế đã làm tròn bằng đúng `total` (VD 16.300.000 → 14.818.182)."""
    guess = (total / (1 + rate.fraction)).to_integral_value()
    for candidate in (guess + offset for offset in (0, -1, 1, -2, 2)):
        if candidate + vat_amount(candidate, rate) == total:
            return candidate
    raise ValueError(f"Không có tiền hàng nào cho tổng {total} với thuế suất {rate}")
