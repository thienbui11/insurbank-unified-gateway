"""Đọc và in số tiền VND dạng chữ số.

VND không có phần lẻ (GĐ-3), nên mọi dấu `.`, `,` hay khoảng trắng đều là dấu ngăn hàng nghìn.
Chuỗi mơ hồ (trộn hai loại dấu, nhóm không đủ 3 chữ số) bị từ chối thay vì đoán: đoán sai một
chữ số trên hóa đơn là đoán sai tiền.
"""

import re
import unicodedata
from decimal import Decimal

_SUFFIX = re.compile(r"\s*(?:vnđ|vnd|đồng|đ)\.?\s*$", re.IGNORECASE)
_PLAIN = re.compile(r"\d+")
_GROUPED = re.compile(r"\d{1,3}(?:(?P<sep>[., ])\d{3})(?:(?P=sep)\d{3})*")


class AmountFormatError(ValueError):
    """Chuỗi không phải số tiền VND hợp lệ hoặc mơ hồ."""


def parse_vnd(text: str) -> Decimal:
    """Đọc "21.838.000", "21,838,000", "21 838 000", "21838000" (có thể kèm "đ"/"đồng"/"VND").

    Raises:
        AmountFormatError: chuỗi rỗng, có phần lẻ, trộn dấu ngăn hoặc nhóm sai độ dài.
    """
    normalized = unicodedata.normalize("NFC", text).replace(" ", " ").strip()
    normalized = _SUFFIX.sub("", normalized).strip()
    if _PLAIN.fullmatch(normalized) or _GROUPED.fullmatch(normalized):
        return Decimal(re.sub(r"[., ]", "", normalized))
    raise AmountFormatError(f"Không đọc được số tiền: {text!r}")


def format_vnd(value: int | Decimal) -> str:
    """In số tiền kiểu Việt Nam: 21838000 → "21.838.000".

    Raises:
        ValueError: số âm hoặc có phần lẻ.
    """
    amount = Decimal(value)
    if amount < 0 or amount != amount.to_integral_value():
        raise ValueError(f"Số tiền VND phải là số nguyên không âm: {value}")
    return f"{int(amount):,}".replace(",", ".")
