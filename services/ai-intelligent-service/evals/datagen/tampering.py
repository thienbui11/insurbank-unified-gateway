"""Các phép giả mạo, theo cột "Kẻ giả mạo sửa gì" (thiết kế OCR, mục 5.4).

Trừ `TOTAL_OVERWRITE`, kẻ giả mạo là người cẩn thận: sửa một chỗ rồi tính lại các số phía sau cho
khớp, chỉ để lọt đúng một bất biến. Mỗi phép là hàm thuần `(invoice, rng) -> (invoice, Tampering)`;
`Tampering.original` ghi giá trị trước khi sửa của mọi trường bị đổi.
"""

import random
from collections.abc import Callable
from dataclasses import replace
from datetime import timedelta
from decimal import Decimal

from evals.datagen.fixtures import unknown_tax_code
from evals.datagen.invoices import vat_for, with_totals
from evals.datagen.spec import Tampering, TamperKind
from insurbank_ai.application.ocr.codec import invoice_to_dict
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.vi_money_words import to_words

Tamper = Callable[[InvoiceExtraction, random.Random], tuple[InvoiceExtraction, Tampering]]


def _inflation(base: Decimal, rng: random.Random) -> Decimal:
    """Khoản thổi phồng 10-80%, làm tròn tới nghìn đồng, ít nhất 1.000."""
    raw = base * Decimal(rng.randint(10, 80)) / 100
    return max(Decimal(1000), (raw / 1000).to_integral_value() * 1000)


def _diff(kind: TamperKind, before: InvoiceExtraction, after: InvoiceExtraction) -> Tampering:
    old, new = _flatten(invoice_to_dict(before)), _flatten(invoice_to_dict(after))
    return Tampering(kind, {path: old[path] for path in sorted(old) if old[path] != new.get(path)})


def _flatten(data: dict[str, object]) -> dict[str, str]:
    flat: dict[str, str] = {}
    for name, value in data.items():
        if name == "line_items" and isinstance(value, list):
            for index, item in enumerate(value):
                for key, sub in item.items():
                    flat[f"line_items[{index}].{key}"] = "" if sub is None else str(sub)
        else:
            flat[name] = "" if value is None else str(value)
    return flat


def line_arithmetic(invoice: InvoiceExtraction, rng: random.Random) -> tuple[InvoiceExtraction, Tampering]:
    index = rng.randrange(len(invoice.line_items))
    lines = list(invoice.line_items)
    old = lines[index].amount or Decimal(0)
    lines[index] = replace(lines[index], amount=old + _inflation(old, rng))
    tampered = with_totals(replace(invoice, line_items=tuple(lines)))
    return tampered, _diff(TamperKind.LINE_ARITHMETIC, invoice, tampered)


def line_sum(invoice: InvoiceExtraction, rng: random.Random) -> tuple[InvoiceExtraction, Tampering]:
    subtotal = invoice.subtotal or Decimal(0)
    new_subtotal = subtotal + _inflation(subtotal, rng)
    vat = vat_for(invoice.line_items, new_subtotal)
    total = new_subtotal + vat
    tampered = replace(
        invoice,
        subtotal=new_subtotal,
        vat_amount=vat,
        total_amount=total,
        amount_in_words=to_words(int(total)),
    )
    return tampered, _diff(TamperKind.LINE_SUM, invoice, tampered)


def vat(invoice: InvoiceExtraction, rng: random.Random) -> tuple[InvoiceExtraction, Tampering]:
    if not any(item.vat_rate is not None and item.vat_rate.is_taxable for item in invoice.line_items):
        raise ValueError("Giả mạo VAT chỉ áp lên hóa đơn có thuế suất khác KCT")
    old_vat = invoice.vat_amount or Decimal(0)
    new_vat = old_vat + _inflation(old_vat, rng)
    total = (invoice.subtotal or Decimal(0)) + new_vat
    tampered = replace(invoice, vat_amount=new_vat, total_amount=total, amount_in_words=to_words(int(total)))
    return tampered, _diff(TamperKind.VAT, invoice, tampered)


def total_overwrite(invoice: InvoiceExtraction, rng: random.Random) -> tuple[InvoiceExtraction, Tampering]:
    """Tô một chữ số của tổng thành chữ số lớn hơn, như ca H4 ("1" → "4"). Mọi thứ khác giữ nguyên."""
    digits = list(str(int(invoice.total_amount or 0)))
    position = next((i for i, d in enumerate(digits) if d != "9"), None)
    if position is None:
        raise ValueError("Tổng toàn chữ số 9, không tô lớn hơn được")
    digits[position] = rng.choice([d for d in "123456789" if d > digits[position]])
    tampered = replace(invoice, total_amount=Decimal("".join(digits)))
    return tampered, _diff(TamperKind.TOTAL_OVERWRITE, invoice, tampered)


def amount_words_digits(
    invoice: InvoiceExtraction, rng: random.Random
) -> tuple[InvoiceExtraction, Tampering]:
    """Tăng số lượng một dòng, tính lại mọi con số nhưng quên sửa tiền bằng chữ."""
    index = rng.randrange(len(invoice.line_items))
    lines = list(invoice.line_items)
    item = lines[index]
    quantity = (item.quantity or Decimal(1)) + rng.randint(1, 3)
    lines[index] = replace(item, quantity=quantity, amount=quantity * (item.unit_price or Decimal(0)))
    tampered = with_totals(replace(invoice, line_items=tuple(lines)), words=False)
    return tampered, _diff(TamperKind.AMOUNT_WORDS_DIGITS, invoice, tampered)


def date_out_of_service(
    invoice: InvoiceExtraction, rng: random.Random
) -> tuple[InvoiceExtraction, Tampering]:
    if invoice.service_start is None:
        raise ValueError("Hóa đơn không có ngày bắt đầu điều trị/sửa chữa")
    tampered = replace(invoice, issue_date=invoice.service_start - timedelta(days=rng.randint(3, 25)))
    return tampered, _diff(TamperKind.DATE_OUT_OF_SERVICE, invoice, tampered)


def unknown_seller(invoice: InvoiceExtraction, rng: random.Random) -> tuple[InvoiceExtraction, Tampering]:
    tampered = replace(invoice, seller_tax_code=unknown_tax_code(rng))
    return tampered, _diff(TamperKind.UNKNOWN_TAX_CODE, invoice, tampered)


TAMPERS: dict[TamperKind, Tamper] = {
    TamperKind.LINE_ARITHMETIC: line_arithmetic,
    TamperKind.LINE_SUM: line_sum,
    TamperKind.VAT: vat,
    TamperKind.TOTAL_OVERWRITE: total_overwrite,
    TamperKind.AMOUNT_WORDS_DIGITS: amount_words_digits,
    TamperKind.DATE_OUT_OF_SERVICE: date_out_of_service,
    TamperKind.UNKNOWN_TAX_CODE: unknown_seller,
}
"""`DUPLICATE_INVOICE_NO` không có ở đây: cần lịch sử claim, chỉ có ở ca golden H3."""
