"""Tính số được xét và số đề xuất chi bằng code (thiết kế tuần 8, mục 5).

- `claimed`: tổng tiền in trên hóa đơn.
- `covered`: phần thuộc phạm vi sau loại trừ, trần theo dòng, thuế, trần theo hồ sơ và hạn mức, **trước**
  chia sẻ chi phí. So `covered` với `claimed` cho ra APPROVE / PARTIAL / REJECT.
- `approved`: `covered` sau đồng chi trả (ngoại trú) hoặc khấu trừ (xe). Đồng chi trả và khấu trừ là
  phần khách tự chịu theo hợp đồng, không phải chi phí bị từ chối, nên không làm hồ sơ thành PARTIAL.

Mỗi điều chỉnh sinh một `Adjustment` có mã điều khoản và bằng chứng bằng số, để báo cáo trích dẫn được.
Đầu vào phải đọc được tiền (cổng OCR ở bước trước); thiếu tiền là lỗi lập trình.
"""

from collections import defaultdict
from collections.abc import Mapping
from dataclasses import dataclass
from decimal import ROUND_HALF_UP, Decimal
from enum import StrEnum

from insurbank_ai.domain.fraud import BenefitUsage
from insurbank_ai.domain.invoice.amounts import format_vnd
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, LineItem, VatRate
from insurbank_ai.domain.invoice.tax import vat_amount
from insurbank_ai.domain.policy.benefits import HealthSchedule, LineCategory, MotorSchedule, Schedule

_ZERO = Decimal(0)
_DONG = Decimal(1)


class ClaimKind(StrEnum):
    INPATIENT = "INPATIENT"
    OUTPATIENT = "OUTPATIENT"
    MOTOR = "MOTOR"


class CodeSource(StrEnum):
    PRINTED = "PRINTED"
    CLASSIFIED = "CLASSIFIED"


class AdjustmentCode(StrEnum):
    LINE_EXCLUDED = "LINE_EXCLUDED"
    BED_CAP = "BED_CAP"
    SURGERY_CAP = "SURGERY_CAP"
    OUTPATIENT_CAP = "OUTPATIENT_CAP"
    ANNUAL_LIMIT = "ANNUAL_LIMIT"
    TOTAL_CAP = "TOTAL_CAP"
    COPAY = "COPAY"
    DEDUCTIBLE = "DEDUCTIBLE"


@dataclass(frozen=True)
class Adjustment:
    code: AdjustmentCode
    clause_id: str | None
    """`None` chỉ với `TOTAL_CAP` (kiểm tra cứng, không phải điều khoản)."""
    detail: str


@dataclass(frozen=True)
class LineCoverage:
    index: int
    description: str | None
    claimed: Decimal
    covered: Decimal
    """Sau loại trừ và trần theo dòng, chưa thuế."""
    item_code: str | None
    code_source: CodeSource | None
    category: LineCategory
    exclusion_clause_id: str | None


@dataclass(frozen=True)
class CapUsage:
    """Mức dùng một trần nội trú theo lần (giường/ngày, phẫu thuật/lần), đầu vào của tín hiệu `NEAR_LIMIT`.

    Trần ngoại trú/lần không tính: trần nhỏ nên hóa đơn khám bình thường hay sát trần (H3 1.350.000 trên
    1.500.000 = 90%); "sát trần" chỉ là dấu hiệu với quyền lợi lớn.
    """

    usage: BenefitUsage
    clause_id: str


@dataclass(frozen=True)
class Coverage:
    kind: ClaimKind
    claimed: Decimal
    covered: Decimal
    approved: Decimal
    lines: tuple[LineCoverage, ...]
    adjustments: tuple[Adjustment, ...]
    usages: tuple[CapUsage, ...]
    benefit_clauses: tuple[str, ...]
    """Điều khoản quyền lợi đã dùng để tính (hạng mục, khấu trừ), sắp xếp."""


def compute_coverage(
    invoice: InvoiceExtraction,
    schedule: Schedule,
    *,
    exclusions: Mapping[int, str] | None = None,
    classified_item_codes: Mapping[int, str] | None = None,
    inpatient_used: Decimal | None = None,
) -> Coverage:
    if invoice.total_amount is None:
        raise ValueError("Thiếu total_amount: cổng OCR phải chặn trước khi tính tiền")
    for index, line in enumerate(invoice.line_items):
        if line.amount is None:
            raise ValueError(f"Thiếu số tiền ở dòng {index}: cổng OCR phải chặn trước khi tính tiền")
    builder = _Builder(invoice, invoice.total_amount, exclusions or {}, classified_item_codes or {})
    if isinstance(schedule, HealthSchedule):
        return builder.health(schedule, inpatient_used)
    return builder.motor(schedule)


def _vnd(value: Decimal) -> str:
    return format_vnd(value.quantize(_DONG, rounding=ROUND_HALF_UP))


class _Builder:
    def __init__(
        self,
        invoice: InvoiceExtraction,
        claimed: Decimal,
        exclusions: Mapping[int, str],
        classified: Mapping[int, str],
    ) -> None:
        self._invoice = invoice
        self._claimed = claimed
        self._exclusions = exclusions
        self._classified = classified
        self._adjustments: list[Adjustment] = []
        self._usages: list[CapUsage] = []

    def _adjust(self, code: AdjustmentCode, clause_id: str | None, detail: str) -> None:
        self._adjustments.append(Adjustment(code, clause_id, detail))

    def _code_of(self, index: int, line: LineItem) -> tuple[str | None, CodeSource | None]:
        if line.item_code:
            return line.item_code, CodeSource.PRINTED
        if index in self._classified:
            return self._classified[index], CodeSource.CLASSIFIED
        return None, None

    def _excluded(self, index: int, line: LineItem, amount: Decimal) -> str | None:
        clause = self._exclusions.get(index)
        if clause is not None:
            self._adjust(
                AdjustmentCode.LINE_EXCLUDED,
                clause,
                f'Dòng {index + 1} "{line.description or ""}" {_vnd(amount)} thuộc loại trừ {clause}',
            )
        return clause

    def _with_vat(self, lines: list[LineCoverage]) -> Decimal:
        """Cộng thuế GTGT theo nhóm thuế suất trên phần được xét (cùng cách làm tròn với tuần 5)."""
        groups: dict[VatRate, Decimal] = defaultdict(Decimal)
        for cov in lines:
            rate = self._invoice.line_items[cov.index].vat_rate
            if rate is not None:
                groups[rate] += cov.covered
        subtotal = sum((cov.covered for cov in lines), _ZERO)
        return subtotal + sum((vat_amount(base, rate) for rate, base in groups.items()), _ZERO)

    def _cap_total(self, covered: Decimal) -> Decimal:
        if covered > self._claimed:
            self._adjust(
                AdjustmentCode.TOTAL_CAP,
                None,
                f"Số được xét {_vnd(covered)} vượt tổng in {_vnd(self._claimed)}, lấy tổng in",
            )
            return self._claimed
        return covered

    def _result(
        self,
        kind: ClaimKind,
        covered: Decimal,
        approved: Decimal,
        lines: list[LineCoverage],
        clauses: set[str],
    ) -> Coverage:
        return Coverage(
            kind=kind,
            claimed=self._claimed,
            covered=covered,
            approved=approved,
            lines=tuple(lines),
            adjustments=tuple(self._adjustments),
            usages=tuple(self._usages),
            benefit_clauses=tuple(sorted(clauses)),
        )

    # Sức khỏe

    def health(self, schedule: HealthSchedule, inpatient_used: Decimal | None) -> Coverage:
        coded = [(i, li, *self._code_of(i, li)) for i, li in enumerate(self._invoice.line_items)]
        categories = [schedule.category_of(code) for _, _, code, _ in coded]
        start, end = self._invoice.service_start, self._invoice.service_end
        stayed = start is not None and end is not None and end > start
        inpatient = stayed or LineCategory.ROOM in categories

        lines: list[LineCoverage] = []
        clauses: set[str] = set()
        for (index, line, code, source), category in zip(coded, categories, strict=True):
            amount = line.amount or _ZERO
            exclusion = self._excluded(index, line, amount)
            covered = _ZERO if exclusion else self._health_line_cap(schedule, index, line, category, amount)
            if exclusion is None and category is LineCategory.SURGERY:
                clauses.add(schedule.surgery_clause)
            lines.append(
                LineCoverage(index, line.description, amount, covered, code, source, category, exclusion)
            )

        with_vat = self._with_vat(lines)
        if inpatient:
            clauses.add(schedule.inpatient_clause)
            covered = self._cap_annual(schedule, with_vat, inpatient_used)
            covered = self._cap_total(covered)
            return self._result(ClaimKind.INPATIENT, covered, covered, lines, clauses)

        clauses.add(schedule.outpatient_clause)
        covered = with_vat
        if covered > schedule.outpatient_per_visit:
            self._adjust(
                AdjustmentCode.OUTPATIENT_CAP,
                schedule.outpatient_clause,
                f"Chi phí ngoại trú {_vnd(covered)} vượt trần {_vnd(schedule.outpatient_per_visit)}/lần",
            )
            covered = schedule.outpatient_per_visit
        covered = self._cap_total(covered)
        approved = (covered * (1 - schedule.outpatient_copay)).quantize(_DONG, rounding=ROUND_HALF_UP)
        if covered > 0:
            self._adjust(
                AdjustmentCode.COPAY,
                schedule.outpatient_clause,
                f"Đồng chi trả {schedule.outpatient_copay * 100:.0f}%: "
                f"khách tự trả {_vnd(covered - approved)}",
            )
        return self._result(ClaimKind.OUTPATIENT, covered, approved, lines, clauses)

    def _health_line_cap(
        self, schedule: HealthSchedule, index: int, line: LineItem, category: LineCategory, amount: Decimal
    ) -> Decimal:
        if category is LineCategory.ROOM:
            days = line.quantity if line.quantity and line.quantity > 0 else Decimal(1)
            per_day = line.unit_price if line.unit_price is not None else amount / days
            self._usages.append(
                CapUsage(
                    BenefitUsage("Tiền giường/ngày", per_day, schedule.bed_per_day), schedule.inpatient_clause
                )
            )
            cap = schedule.bed_per_day * min(days, Decimal(schedule.bed_max_days))
            if amount > cap:
                self._adjust(
                    AdjustmentCode.BED_CAP,
                    schedule.inpatient_clause,
                    f"Dòng {index + 1} tiền giường {_vnd(amount)} cho {days} ngày vượt trần "
                    f"{_vnd(schedule.bed_per_day)}/ngày, tối đa {schedule.bed_max_days} ngày: "
                    f"xét {_vnd(cap)}",
                )
                return cap
            return amount
        if category is LineCategory.SURGERY:
            self._usages.append(
                CapUsage(
                    BenefitUsage("Phẫu thuật", amount, schedule.surgery_per_event), schedule.surgery_clause
                )
            )
            if amount > schedule.surgery_per_event:
                self._adjust(
                    AdjustmentCode.SURGERY_CAP,
                    schedule.surgery_clause,
                    f"Dòng {index + 1} phẫu thuật {_vnd(amount)} vượt trần "
                    f"{_vnd(schedule.surgery_per_event)}/lần",
                )
                return schedule.surgery_per_event
        return amount

    def _cap_annual(self, schedule: HealthSchedule, covered: Decimal, used: Decimal | None) -> Decimal:
        remaining = max(_ZERO, schedule.inpatient_annual_limit - (used or _ZERO))
        if covered > remaining:
            self._adjust(
                AdjustmentCode.ANNUAL_LIMIT,
                schedule.inpatient_clause,
                f"Hạn mức nội trú năm {_vnd(schedule.inpatient_annual_limit)}, "
                f"đã dùng {_vnd(used or _ZERO)}, còn {_vnd(remaining)}",
            )
            return remaining
        return covered

    # Xe

    def motor(self, schedule: MotorSchedule) -> Coverage:
        lines: list[LineCoverage] = []
        for index, line in enumerate(self._invoice.line_items):
            amount = line.amount or _ZERO
            code, source = self._code_of(index, line)
            exclusion = self._excluded(index, line, amount)
            covered = _ZERO if exclusion else amount
            lines.append(
                LineCoverage(
                    index, line.description, amount, covered, code, source, LineCategory.OTHER, exclusion
                )
            )
        covered = self._cap_total(self._with_vat(lines))
        clauses: set[str] = set()
        approved = covered
        if covered > 0:
            clauses.update((schedule.scope_clause, schedule.deductible_clause))
            approved = max(_ZERO, covered - schedule.deductible)
            self._adjust(
                AdjustmentCode.DEDUCTIBLE,
                schedule.deductible_clause,
                f"Khấu trừ {_vnd(schedule.deductible)} mỗi vụ tổn thất",
            )
        return self._result(ClaimKind.MOTOR, covered, approved, lines, clauses)
