"""Bộ kiểm tra cứng trên kết quả trích xuất hóa đơn (thiết kế OCR, mục 5.5).

Bộ kiểm tra chỉ phát hiện và trả mã lý do; nó không bao giờ sửa giá trị đã đọc. Một kiểm tra thiếu
dữ liệu đầu vào thì bỏ qua, vì trường thiếu đã được báo bằng `MISSING_REQUIRED_FIELD`.

Thứ tự kết quả tất định: trường bắt buộc → định dạng → từng dòng → tổng các dòng → thuế → tổng →
tiền bằng chữ → ngày.
"""

import re
from collections.abc import Iterator
from dataclasses import dataclass
from datetime import timedelta
from decimal import Decimal
from enum import StrEnum
from typing import Final

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType, VatRate
from insurbank_ai.domain.invoice.tax import vat_amount
from insurbank_ai.domain.invoice.vi_money_words import AmountWordsParseError, parse_words


class FindingCode(StrEnum):
    MISSING_REQUIRED_FIELD = "MISSING_REQUIRED_FIELD"
    INVALID_TAX_CODE_FORMAT = "INVALID_TAX_CODE_FORMAT"
    INVALID_INVOICE_SYMBOL_FORMAT = "INVALID_INVOICE_SYMBOL_FORMAT"
    LINE_ARITHMETIC_MISMATCH = "LINE_ARITHMETIC_MISMATCH"
    LINE_SUM_MISMATCH = "LINE_SUM_MISMATCH"
    VAT_MISMATCH = "VAT_MISMATCH"
    TOTAL_MISMATCH = "TOTAL_MISMATCH"
    AMOUNT_WORDS_DIGITS_MISMATCH = "AMOUNT_WORDS_DIGITS_MISMATCH"
    AMOUNT_WORDS_UNPARSEABLE = "AMOUNT_WORDS_UNPARSEABLE"
    DATE_INCONSISTENT = "DATE_INCONSISTENT"
    EINVOICE_NOT_FOUND = "EINVOICE_NOT_FOUND"
    EINVOICE_MISMATCH = "EINVOICE_MISMATCH"
    EINVOICE_UNAVAILABLE = "EINVOICE_UNAVAILABLE"


@dataclass(frozen=True)
class Finding:
    code: FindingCode
    field: str
    expected: str | None
    actual: str | None
    message: str


ISSUE_DATE_GRACE_DAYS: Final = 30
"""Hóa đơn phát hành muộn nhất 30 ngày sau ngày kết thúc điều trị/sửa chữa.

Bệnh viện và garage thường xuất hóa đơn ngay khi ra viện hoặc giao xe; quá một tháng là bất thường
đủ để chuyển người xem xét. Đây là giả định của bộ dữ liệu, không trích từ văn bản pháp luật.
"""

_E_INVOICE_REQUIRED: Final = (
    "invoice_symbol",
    "invoice_no",
    "issue_date",
    "seller_tax_code",
    "line_items",
    "total_amount",
    "amount_in_words",
)
_REQUIRED: Final[dict[InvoiceType, tuple[str, ...]]] = {
    InvoiceType.HOSPITAL: _E_INVOICE_REQUIRED,
    InvoiceType.GARAGE: (*_E_INVOICE_REQUIRED, "plate_number"),
    # Phiếu viết tay không phải hóa đơn điện tử: không có ký hiệu, mã tra cứu, MST hay thuế.
    InvoiceType.REPAIR_SLIP_HANDWRITTEN: ("seller_name", "plate_number", "line_items", "total_amount"),
}

_TAX_CODE: Final = re.compile(r"\d{10}(?:-\d{3})?")
_INVOICE_SYMBOL: Final = re.compile(r"[1-6][CK]\d{2}[TDLMNBGH][A-Z]{2}")
"""Mẫu số + ký hiệu hóa đơn điện tử, TT 78/2021/TT-BTC Điều 4 khoản 1 (đối chiếu ngày 06/12/2026).

- Mẫu số: một chữ số 1-6 (1 = hóa đơn GTGT, 2 = hóa đơn bán hàng, ...).
- Ký hiệu 6 ký tự: C (có mã của cơ quan thuế) hoặc K (không mã); 2 chữ số cuối của năm lập;
  một chữ T/D/L/M/N/B/G/H (loại hóa đơn điện tử); 2 chữ cái người bán tự đặt, mặc định "YY".
- Ví dụ trong văn bản: "1C22TAA", "1K23TYY".

TT 32/2025/TT-BTC thay thế TT 78 từ giữa năm 2025; chưa xác minh được TT 32 có đổi quy tắc này không.
"""


def validate(extraction: InvoiceExtraction) -> tuple[Finding, ...]:
    """Chạy mọi kiểm tra cứng; tuple rỗng nghĩa là không phát hiện gì."""
    return (
        *_check_required(extraction),
        *_check_formats(extraction),
        *_check_line_arithmetic(extraction),
        *_check_line_sum(extraction),
        *_check_vat(extraction),
        *_check_total(extraction),
        *_check_amount_words(extraction),
        *_check_dates(extraction),
    )


def required_fields(invoice_type: InvoiceType) -> tuple[str, ...]:
    """Tên các trường bắt buộc theo loại chứng từ (dùng chung cho bộ kiểm tra và extractor giả)."""
    return _REQUIRED[invoice_type]


def _check_required(x: InvoiceExtraction) -> Iterator[Finding]:
    for name in required_fields(x.invoice_type):
        value = getattr(x, name)
        if _is_missing(value):
            yield Finding(
                FindingCode.MISSING_REQUIRED_FIELD, name, None, None, f"Thiếu trường bắt buộc {name}"
            )


def _is_missing(value: object) -> bool:
    if isinstance(value, str):
        return not value.strip()
    return value is None or value == ()


def _check_formats(x: InvoiceExtraction) -> Iterator[Finding]:
    if x.seller_tax_code and not _TAX_CODE.fullmatch(x.seller_tax_code.strip()):
        yield Finding(
            FindingCode.INVALID_TAX_CODE_FORMAT,
            "seller_tax_code",
            "10 chữ số hoặc 10-3 chữ số",
            x.seller_tax_code,
            "MST người bán sai định dạng",
        )
    e_invoice = x.invoice_type in (InvoiceType.HOSPITAL, InvoiceType.GARAGE)
    if e_invoice and x.invoice_symbol and not _INVOICE_SYMBOL.fullmatch(x.invoice_symbol.strip()):
        yield Finding(
            FindingCode.INVALID_INVOICE_SYMBOL_FORMAT,
            "invoice_symbol",
            "mẫu số + ký hiệu theo TT 78/2021, VD 1C26TAA",
            x.invoice_symbol,
            "Ký hiệu hóa đơn sai định dạng",
        )


def _check_line_arithmetic(x: InvoiceExtraction) -> Iterator[Finding]:
    for index, line in enumerate(x.line_items):
        if line.quantity is None or line.unit_price is None or line.amount is None:
            continue
        expected = line.quantity * line.unit_price
        if expected != line.amount:
            yield Finding(
                FindingCode.LINE_ARITHMETIC_MISMATCH,
                f"line_items[{index}].amount",
                _money(expected),
                _money(line.amount),
                f"Dòng {index + 1}: số lượng × đơn giá khác thành tiền",
            )


def _check_line_sum(x: InvoiceExtraction) -> Iterator[Finding]:
    amounts = _line_amounts(x)
    if amounts is None or x.subtotal is None:
        return
    expected = sum(amounts, Decimal(0))
    if expected != x.subtotal:
        yield Finding(
            FindingCode.LINE_SUM_MISMATCH,
            "subtotal",
            _money(expected),
            _money(x.subtotal),
            "Tổng thành tiền các dòng khác cộng tiền hàng",
        )


def _check_vat(x: InvoiceExtraction) -> Iterator[Finding]:
    rates = _line_rates(x)
    if x.vat_amount is None or rates is None:
        return
    distinct = set(rates)
    if len(distinct) == 1 and x.subtotal is not None:
        # Một thuế suất: tính trên cộng tiền hàng đã in, để lỗi cộng dòng chỉ báo một mã (LINE_SUM).
        expected = vat_amount(x.subtotal, next(iter(distinct)))
    else:
        amounts = _line_amounts(x)
        if amounts is None:
            return
        expected = sum(
            (
                vat_amount(
                    sum((a for a, r in zip(amounts, rates, strict=True) if r is rate), Decimal(0)), rate
                )
                for rate in sorted(distinct)
            ),
            Decimal(0),
        )
    if expected != x.vat_amount:
        yield Finding(
            FindingCode.VAT_MISMATCH,
            "vat_amount",
            _money(expected),
            _money(x.vat_amount),
            "Tiền thuế khác thuế suất × tiền hàng",
        )


def _check_total(x: InvoiceExtraction) -> Iterator[Finding]:
    if x.subtotal is None or x.total_amount is None:
        return
    vat = x.vat_amount
    if vat is None:
        rates = _line_rates(x)
        if rates is None or any(rate.is_taxable for rate in rates):
            return  # Có thuế nhưng không đọc được tiền thuế: không đủ dữ liệu để kết luận.
        vat = Decimal(0)
    expected = x.subtotal + vat
    if expected != x.total_amount:
        yield Finding(
            FindingCode.TOTAL_MISMATCH,
            "total_amount",
            _money(expected),
            _money(x.total_amount),
            "Cộng tiền hàng + thuế khác tổng thanh toán",
        )


def _check_amount_words(x: InvoiceExtraction) -> Iterator[Finding]:
    if x.amount_in_words is None or not x.amount_in_words.strip() or x.total_amount is None:
        return
    try:
        in_words = parse_words(x.amount_in_words)
    except AmountWordsParseError:
        yield Finding(
            FindingCode.AMOUNT_WORDS_UNPARSEABLE,
            "amount_in_words",
            None,
            None,
            "Không đọc được số tiền bằng chữ",
        )
        return
    if Decimal(in_words) != x.total_amount:
        yield Finding(
            FindingCode.AMOUNT_WORDS_DIGITS_MISMATCH,
            "amount_in_words",
            _money(x.total_amount),
            _money(Decimal(in_words)),
            "Số tiền bằng chữ khác tổng bằng số",
        )


def _check_dates(x: InvoiceExtraction) -> Iterator[Finding]:
    start, end, issued = x.service_start, x.service_end, x.issue_date
    if start is not None and end is not None and start > end:
        yield Finding(
            FindingCode.DATE_INCONSISTENT,
            "service_end",
            f">= {start.isoformat()}",
            end.isoformat(),
            "Ngày kết thúc trước ngày bắt đầu",
        )
    if issued is not None and start is not None and issued < start:
        yield Finding(
            FindingCode.DATE_INCONSISTENT,
            "issue_date",
            f">= {start.isoformat()}",
            issued.isoformat(),
            "Hóa đơn lập trước ngày bắt đầu điều trị/sửa chữa",
        )
    if issued is not None and end is not None and issued > end + timedelta(days=ISSUE_DATE_GRACE_DAYS):
        latest = end + timedelta(days=ISSUE_DATE_GRACE_DAYS)
        yield Finding(
            FindingCode.DATE_INCONSISTENT,
            "issue_date",
            f"<= {latest.isoformat()}",
            issued.isoformat(),
            f"Hóa đơn lập quá {ISSUE_DATE_GRACE_DAYS} ngày sau ngày kết thúc",
        )


def _line_amounts(x: InvoiceExtraction) -> list[Decimal] | None:
    amounts = [line.amount for line in x.line_items]
    if not amounts or any(a is None for a in amounts):
        return None
    return [a for a in amounts if a is not None]


def _line_rates(x: InvoiceExtraction) -> list[VatRate] | None:
    rates = [line.vat_rate for line in x.line_items]
    if not rates or any(r is None for r in rates):
        return None
    return [r for r in rates if r is not None]


def _money(value: Decimal) -> str:
    # Không dùng normalize(): Decimal("12250000").normalize() in ra "1.225E+7".
    return str(int(value)) if value == value.to_integral_value() else f"{value:f}"
