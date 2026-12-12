"""Kết quả đối chiếu hóa đơn với cơ quan thuế (thiết kế OCR, mục 5.5).

Quy tắc chốt: `UNAVAILABLE` (không tra cứu được) KHÔNG bao giờ được coi là hợp lệ, luôn phải chuyển
người xem xét. Phiếu viết tay không phải hóa đơn điện tử nên `NOT_ELIGIBLE`, không cần xem xét vì
việc đó không phải bất thường.
"""

from collections.abc import Sequence
from dataclasses import dataclass
from enum import StrEnum
from typing import Final

from insurbank_ai.domain.invoice.validation import Finding, FindingCode


class VerificationStatus(StrEnum):
    VERIFIED = "VERIFIED"
    MISMATCH = "MISMATCH"
    NOT_FOUND = "NOT_FOUND"
    UNAVAILABLE = "UNAVAILABLE"
    NOT_ELIGIBLE = "NOT_ELIGIBLE"


@dataclass(frozen=True)
class FieldMismatch:
    field: str
    registered: str
    """Giá trị đã đăng ký ở cơ quan thuế (ngày ISO, tiền là số nguyên dạng chuỗi)."""
    read: str
    """Giá trị extractor đọc được, cùng định dạng với `registered`."""


@dataclass(frozen=True)
class VerificationResult:
    status: VerificationStatus
    mismatches: tuple[FieldMismatch, ...] = ()
    detail: str | None = None


KEY_FIELDS: Final = ("seller_tax_code", "invoice_symbol", "invoice_no")
"""Bộ ba định danh hóa đơn: tra theo đúng chuỗi, không "sửa" văn bản OCR."""
COMPARED_FIELDS: Final = ("issue_date", "total_amount")
"""Trường đem so với bản đã đăng ký sau khi tìm thấy hóa đơn."""


def verification_findings(result: VerificationResult) -> tuple[Finding, ...]:
    match result.status:
        case VerificationStatus.NOT_FOUND:
            return (
                Finding(
                    FindingCode.EINVOICE_NOT_FOUND,
                    "invoice_no",
                    None,
                    None,
                    result.detail or "Không tìm thấy hóa đơn trong hệ thống tra cứu.",
                ),
            )
        case VerificationStatus.MISMATCH:
            return tuple(
                Finding(
                    FindingCode.EINVOICE_MISMATCH,
                    m.field,
                    m.registered,
                    m.read,
                    f"Trường {m.field} khác bản đăng ký: đăng ký {m.registered}, đọc được {m.read}.",
                )
                for m in result.mismatches
            )
        case VerificationStatus.UNAVAILABLE:
            return (
                Finding(
                    FindingCode.EINVOICE_UNAVAILABLE,
                    "einvoice",
                    None,
                    None,
                    result.detail or "Không tra cứu được hóa đơn; chuyển người xem xét.",
                ),
            )
        case VerificationStatus.VERIFIED | VerificationStatus.NOT_ELIGIBLE:
            return ()


def needs_review(findings: Sequence[Finding]) -> tuple[bool, tuple[str, ...]]:
    """(cần người xem xét, các mã lý do duy nhất theo thứ tự xuất hiện)."""
    reasons = tuple(dict.fromkeys(f.code.value for f in findings))
    return bool(reasons), reasons
