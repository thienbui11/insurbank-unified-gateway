"""Chuyển `InvoiceExtraction` qua lại với dict JSON (số nguyên khi có thể, ngày ISO).

Dùng chung cho bộ sinh dữ liệu (`evals/datagen/spec.py`, JSON golden phải giữ nguyên từng byte) và
cho adapter đọc đầu ra model. Chỉ dùng thư viện chuẩn: `src` không import `evals`.
"""

from collections.abc import Mapping
from dataclasses import fields
from datetime import date
from decimal import Decimal
from enum import StrEnum
from typing import Any

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType, LineItem, VatRate

_MONEY = frozenset({"subtotal", "vat_amount", "total_amount"})
_DATES = frozenset({"issue_date", "service_start", "service_end"})
_LINE_DECIMALS = frozenset({"quantity", "unit_price", "amount"})


def decimal_string(value: Decimal) -> str:
    """Tiền trong JSON của API (thiết kế OCR 5.8): chuỗi thập phân không cố định số lẻ, không số 0 thừa.

    `16300000` → `"16300000"`, `1000.50` → `"1000.5"`. Bên gọi bảo đảm giá trị hữu hạn, không âm,
    tối đa 2 số lẻ, nên kết quả khớp `^\\d{1,17}(\\.\\d{1,2})?$`.
    """
    if value == value.to_integral_value():
        return str(int(value))
    return format(value.normalize(), "f")


def _json_value(value: object) -> object:
    if isinstance(value, Decimal):
        return int(value) if value == value.to_integral_value() else str(value)
    if isinstance(value, StrEnum):
        return value.value
    if isinstance(value, date):
        return value.isoformat()
    return value


def invoice_to_dict(invoice: InvoiceExtraction) -> dict[str, object]:
    result: dict[str, object] = {}
    for f in fields(invoice):
        value = getattr(invoice, f.name)
        if f.name == "line_items":
            result[f.name] = [
                {lf.name: _json_value(getattr(line, lf.name)) for lf in fields(LineItem)} for line in value
            ]
        else:
            result[f.name] = _json_value(value)
    return result


def invoice_from_dict(data: Mapping[str, Any]) -> InvoiceExtraction:
    known = {f.name for f in fields(InvoiceExtraction)}
    unknown = set(data) - known
    if unknown:
        raise ValueError(f"Trường lạ trong hóa đơn: {sorted(unknown)}")
    values: dict[str, Any] = {}
    for name, raw in data.items():
        if raw is None:
            values[name] = None
        elif name == "invoice_type":
            values[name] = InvoiceType(raw)
        elif name in _MONEY:
            values[name] = Decimal(str(raw))
        elif name in _DATES:
            values[name] = date.fromisoformat(raw)
        elif name == "line_items":
            values[name] = tuple(_line_from_dict(line) for line in raw)
        else:
            values[name] = raw
    return InvoiceExtraction(**values)


def _line_from_dict(data: Mapping[str, Any]) -> LineItem:
    known = {f.name for f in fields(LineItem)}
    unknown = set(data) - known
    if unknown:
        raise ValueError(f"Trường lạ trong dòng hàng: {sorted(unknown)}")
    values: dict[str, Any] = {}
    for name, raw in data.items():
        if raw is None:
            values[name] = None
        elif name in _LINE_DECIMALS:
            values[name] = Decimal(str(raw))
        elif name == "vat_rate":
            values[name] = VatRate(raw)
        else:
            values[name] = raw
    return LineItem(**values)
