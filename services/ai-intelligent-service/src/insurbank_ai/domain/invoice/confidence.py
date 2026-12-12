"""Tình huống kiểm tra của từng trường trọng yếu: nền để đo độ tin cậy bằng số đo thật.

Một trường chỉ đáng tin hơn khi có thứ gì đó thực sự đối chiếu nó. Module này chỉ phân loại, chưa
tính số: mỗi trường rơi vào đúng một tình huống theo thứ tự ưu tiên
MISSING > FLAGGED > CROSS_CHECKED > FORMAT_ONLY > UNCHECKED.

Quy tắc tín nhiệm: một trường chỉ là CROSS_CHECKED khi có kiểm tra chạm tới nó đã chạy VÀ đạt. Kiểm
tra đối chiếu chéo báo lệch thì gắn cờ mọi trường nó chạm (code không biết toán hạng nào đọc sai) và
không công nhận trường nào. Đọc số tiền bằng chữ thất bại (UNPARSEABLE) không phải một phép so sánh
nên không công nhận `total_amount`. Ngày phát hành chỉ được `DATES` công nhận khi phép so sánh ngày
phát hành thực sự chạy.
"""

from enum import StrEnum
from typing import Final

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.validation import CheckKind, FindingCode, ValidationOutcome
from insurbank_ai.domain.invoice.verification import VerificationResult, VerificationStatus


class CheckSituation(StrEnum):
    MISSING = "MISSING"
    """Không đọc được giá trị."""
    FLAGGED = "FLAGGED"
    """Có kiểm tra báo bất thường chạm trường này."""
    CROSS_CHECKED = "CROSS_CHECKED"
    """Đã đối chiếu chéo với trường khác hoặc với cơ quan thuế và khớp."""
    FORMAT_ONLY = "FORMAT_ONLY"
    """Chỉ qua kiểm tra định dạng, chưa có đối chiếu chéo."""
    UNCHECKED = "UNCHECKED"
    """Không kiểm tra nào chạm tới."""


CONFIDENCE_FIELDS: Final = (
    "invoice_symbol",
    "invoice_no",
    "issue_date",
    "seller_tax_code",
    "buyer_name",
    "subtotal",
    "vat_amount",
    "total_amount",
    "amount_in_words",
)
"""Trùng `evals.ocr.metrics.CRITICAL_FIELDS`; test bên eval giữ hai danh sách đồng bộ."""

_FORMAT_CHECKS: Final = {
    CheckKind.FORMAT_TAX_CODE: ("seller_tax_code",),
    CheckKind.FORMAT_SYMBOL: ("invoice_symbol",),
}
_CROSS_CHECKS: Final = {
    CheckKind.LINE_SUM: ("subtotal",),
    CheckKind.VAT: ("vat_amount", "subtotal"),
    CheckKind.TOTAL: ("total_amount", "subtotal", "vat_amount"),
    CheckKind.AMOUNT_WORDS: ("amount_in_words", "total_amount"),
    CheckKind.DATES: ("issue_date",),
}
_MISMATCH_FLAGS: Final = {
    FindingCode.LINE_SUM_MISMATCH: _CROSS_CHECKS[CheckKind.LINE_SUM],
    FindingCode.VAT_MISMATCH: _CROSS_CHECKS[CheckKind.VAT],
    FindingCode.TOTAL_MISMATCH: _CROSS_CHECKS[CheckKind.TOTAL],
    FindingCode.AMOUNT_WORDS_DIGITS_MISMATCH: _CROSS_CHECKS[CheckKind.AMOUNT_WORDS],
}
_CODE_CHECK: Final = {
    FindingCode.LINE_SUM_MISMATCH: CheckKind.LINE_SUM,
    FindingCode.VAT_MISMATCH: CheckKind.VAT,
    FindingCode.TOTAL_MISMATCH: CheckKind.TOTAL,
    FindingCode.AMOUNT_WORDS_DIGITS_MISMATCH: CheckKind.AMOUNT_WORDS,
    FindingCode.AMOUNT_WORDS_UNPARSEABLE: CheckKind.AMOUNT_WORDS,
}
_VERIFIED_FIELDS: Final = ("seller_tax_code", "invoice_symbol", "invoice_no", "issue_date", "total_amount")
_KEY_FIELDS: Final = ("seller_tax_code", "invoice_symbol", "invoice_no")


def field_situations(
    extraction: InvoiceExtraction, outcome: ValidationOutcome, verification: VerificationResult
) -> dict[str, CheckSituation]:
    """Phân loại từng trường trong `CONFIDENCE_FIELDS`.

    `UNAVAILABLE` và `NOT_ELIGIBLE` không đóng góp gì: chưa tra cứu được thì không có đối chiếu để
    công nhận, nhưng cũng không phải bất thường của trường.
    """
    flagged = {f.field for f in outcome.findings}
    failed: set[CheckKind] = set()
    for finding in outcome.findings:
        flagged.update(_MISMATCH_FLAGS.get(finding.code, ()))
        if finding.code in _CODE_CHECK:
            failed.add(_CODE_CHECK[finding.code])
    cross_checked: set[str] = set()
    format_checked: set[str] = set()
    for kind in outcome.checks_run - failed:
        if kind is not CheckKind.DATES:
            cross_checked.update(_CROSS_CHECKS.get(kind, ()))
        format_checked.update(_FORMAT_CHECKS.get(kind, ()))
    if CheckKind.DATES in outcome.checks_run and _issue_date_compared(extraction):
        cross_checked.add("issue_date")
    match verification.status:
        case VerificationStatus.VERIFIED:
            cross_checked.update(_VERIFIED_FIELDS)
        case VerificationStatus.NOT_FOUND:
            flagged.update(_KEY_FIELDS)
        case VerificationStatus.MISMATCH:
            flagged.update(m.field for m in verification.mismatches)
        case _:
            pass
    return {
        name: _situation(
            _is_missing(getattr(extraction, name)),
            name in flagged,
            name in cross_checked,
            name in format_checked,
        )
        for name in CONFIDENCE_FIELDS
    }


def _issue_date_compared(x: InvoiceExtraction) -> bool:
    """Ngày phát hành chỉ được so khi có ngày bắt đầu hoặc kết thúc dịch vụ để đối chiếu."""
    return x.issue_date is not None and (x.service_start is not None or x.service_end is not None)


def _situation(missing: bool, flagged: bool, cross_checked: bool, format_checked: bool) -> CheckSituation:
    if missing:
        return CheckSituation.MISSING
    if flagged:
        return CheckSituation.FLAGGED
    if cross_checked:
        return CheckSituation.CROSS_CHECKED
    if format_checked:
        return CheckSituation.FORMAT_ONLY
    return CheckSituation.UNCHECKED


def _is_missing(value: object) -> bool:
    return value is None or (isinstance(value, str) and not value.strip())
