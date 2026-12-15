"""Bảng quyền lợi máy đọc được theo phiên bản quy tắc (thiết kế tuần 8, mục 4).

Văn bản điều khoản (`mock-data/policy-rules/*.md`) là để người và LLM đọc; con số dùng để tính tiền
nằm ở đây, mỗi con số mang mã điều khoản nguồn. `text_terms()` liệt kê đúng chuỗi phải có trong điều
khoản đó, và một test đối chiếu với văn bản thật, nên bảng và văn bản không lệch nhau âm thầm.

Ánh xạ tín hiệu Fraud Score → điều khoản cũng ở đây, vì mã điều khoản thuộc về phiên bản quy tắc.
"""

from collections.abc import Mapping
from dataclasses import dataclass, field
from decimal import Decimal
from enum import StrEnum
from types import MappingProxyType

from insurbank_ai.domain.fraud import LineOfBusiness, SignalCode
from insurbank_ai.domain.invoice.amounts import format_vnd


class UnknownProductVersionError(LookupError):
    """Phiên bản quy tắc chưa có bảng quyền lợi: không thẩm định tự động được."""


class LineCategory(StrEnum):
    ROOM = "ROOM"
    SURGERY = "SURGERY"
    OTHER = "OTHER"


@dataclass(frozen=True)
class HealthSchedule:
    product_version: str
    inpatient_clause: str
    inpatient_annual_limit: Decimal
    bed_per_day: Decimal
    bed_max_days: int
    surgery_clause: str
    surgery_per_event: Decimal
    outpatient_clause: str
    outpatient_per_visit: Decimal
    outpatient_copay: Decimal
    """Phần khách tự trả, dạng phân số (0.20 = 20%)."""
    invoice_clause: str
    """Điều khoản về chứng từ hợp lệ, trích khi ảnh hóa đơn không đọc chắc được."""
    line_exclusions: tuple[str, ...]
    room_codes: frozenset[str]
    surgery_codes: frozenset[str]
    signal_clauses: Mapping[SignalCode, str] = field(default_factory=lambda: MappingProxyType({}))

    @property
    def line_of_business(self) -> LineOfBusiness:
        return LineOfBusiness.HEALTH

    def category_of(self, item_code: str | None) -> LineCategory:
        if item_code in self.room_codes:
            return LineCategory.ROOM
        if item_code in self.surgery_codes:
            return LineCategory.SURGERY
        return LineCategory.OTHER

    def text_terms(self) -> tuple[tuple[str, str], ...]:
        """(mã điều khoản, chuỗi phải xuất hiện nguyên văn trong điều khoản đó)."""
        return (
            (self.inpatient_clause, format_vnd(self.inpatient_annual_limit)),
            (self.inpatient_clause, format_vnd(self.bed_per_day)),
            (self.inpatient_clause, f"{self.bed_max_days} ngày"),
            (self.surgery_clause, format_vnd(self.surgery_per_event)),
            (self.outpatient_clause, format_vnd(self.outpatient_per_visit)),
            (self.outpatient_clause, f"{self.outpatient_copay * 100:.0f}%"),
        )

    def referenced_clauses(self) -> set[str]:
        return {
            self.inpatient_clause,
            self.surgery_clause,
            self.outpatient_clause,
            self.invoice_clause,
            *self.line_exclusions,
            *self.signal_clauses.values(),
        }


@dataclass(frozen=True)
class MotorSchedule:
    product_version: str
    scope_clause: str
    deductible_clause: str
    deductible: Decimal
    """Khấu trừ mỗi vụ tổn thất."""
    alcohol_exclusion_clause: str
    licence_exclusion_clause: str
    invoice_clause: str
    line_exclusions: tuple[str, ...]
    signal_clauses: Mapping[SignalCode, str] = field(default_factory=lambda: MappingProxyType({}))

    @property
    def line_of_business(self) -> LineOfBusiness:
        return LineOfBusiness.MOTOR

    def text_terms(self) -> tuple[tuple[str, str], ...]:
        return ((self.deductible_clause, format_vnd(self.deductible)),)

    def referenced_clauses(self) -> set[str]:
        return {
            self.scope_clause,
            self.deductible_clause,
            self.alcohol_exclusion_clause,
            self.licence_exclusion_clause,
            self.invoice_clause,
            *self.line_exclusions,
            *self.signal_clauses.values(),
        }


Schedule = HealthSchedule | MotorSchedule

_SK_2026_1 = HealthSchedule(
    product_version="SK-2026.1",
    inpatient_clause="SK-4.1",
    inpatient_annual_limit=Decimal(100_000_000),
    bed_per_day=Decimal(2_000_000),
    bed_max_days=60,
    surgery_clause="SK-4.2",
    surgery_per_event=Decimal(50_000_000),
    outpatient_clause="SK-4.3",
    outpatient_per_visit=Decimal(1_500_000),
    outpatient_copay=Decimal("0.20"),
    invoice_clause="SK-6.1",
    line_exclusions=("SK-5.1", "SK-5.2", "SK-5.3"),
    room_codes=frozenset({"MED-ROOM-STD"}),
    surgery_codes=frozenset({"MED-APPX-LAP", "MED-DISC-SURG"}),
    signal_clauses=MappingProxyType(
        {
            SignalCode.DUP_INVOICE: "SK-6.2",
            SignalCode.IMAGE_NEAR_DUP: "SK-6.2",
            SignalCode.EINVOICE_MISMATCH: "SK-6.1",
            SignalCode.LOOKUP_FAIL: "SK-6.1",
            SignalCode.PRICE_INFLATION: "SK-6.3",
            SignalCode.EARLY_CLAIM: "SK-3.1",
            SignalCode.DATE_INCONSISTENT: "SK-3.1",
        }
    ),
)

_XE_2026_1 = MotorSchedule(
    product_version="XE-2026.1",
    scope_clause="XE-2.1",
    deductible_clause="XE-3.1",
    deductible=Decimal(500_000),
    alcohol_exclusion_clause="XE-5.1",
    licence_exclusion_clause="XE-5.2",
    invoice_clause="XE-6.1",
    line_exclusions=("XE-5.4",),
    signal_clauses=MappingProxyType(
        {
            SignalCode.DATE_INCONSISTENT: "XE-5.3",
            SignalCode.PHOTO_META_MISMATCH: "XE-5.3",
            SignalCode.PLATE_MISMATCH: "XE-6.1",
            SignalCode.NON_PARTNER_NO_SURVEY: "XE-4.1",
        }
    ),
)

_SCHEDULES: Mapping[str, Schedule] = MappingProxyType(
    {s.product_version: s for s in (_SK_2026_1, _XE_2026_1)}
)


def schedule_for(product_version: str) -> Schedule:
    try:
        return _SCHEDULES[product_version]
    except KeyError:
        raise UnknownProductVersionError(f"Chưa có bảng quyền lợi cho phiên bản {product_version}") from None
