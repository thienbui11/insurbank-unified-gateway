"""Tính số được xét và số đề xuất chi bằng code (thiết kế tuần 8, mục 5)."""

from datetime import date
from decimal import Decimal

import pytest

from insurbank_ai.domain.claim.coverage import (
    AdjustmentCode,
    ClaimKind,
    CodeSource,
    Coverage,
    compute_coverage,
)
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType, LineItem, VatRate
from insurbank_ai.domain.policy.benefits import LineCategory, schedule_for

SK = schedule_for("SK-2026.1")
XE = schedule_for("XE-2026.1")
DAY = date(2026, 11, 3)


def _line(amount: int, code: str | None = None, qty: int = 1, vat: VatRate | None = VatRate.KCT) -> LineItem:
    return LineItem(
        description=f"dòng {code or 'không mã'}",
        item_code=code,
        quantity=Decimal(qty),
        unit_price=Decimal(amount) / qty,
        amount=Decimal(amount),
        vat_rate=vat,
    )


def _hospital(*lines: LineItem, total: int | None = None, end: date = DAY) -> InvoiceExtraction:
    amount = sum((li.amount or Decimal(0) for li in lines), Decimal(0))
    return InvoiceExtraction(
        invoice_type=InvoiceType.HOSPITAL,
        service_start=DAY,
        service_end=end,
        line_items=lines,
        total_amount=Decimal(total) if total is not None else amount,
    )


def _garage(*lines: LineItem, total: int) -> InvoiceExtraction:
    return InvoiceExtraction(invoice_type=InvoiceType.GARAGE, line_items=lines, total_amount=Decimal(total))


def _codes(coverage: Coverage) -> list[AdjustmentCode]:
    return [a.code for a in coverage.adjustments]


# Ngoại trú


def test_outpatient_with_excluded_supplement_matches_h2() -> None:
    invoice = _hospital(
        _line(150_000, "MED-EXAM-OUT"),
        _line(180_000, "MED-BLOOD"),
        _line(40_000, "MED-PARA", qty=20),
        _line(730_000, qty=20),
        _line(850_000),
    )

    coverage = compute_coverage(invoice, SK, exclusions={4: "SK-5.1"})

    assert coverage.kind is ClaimKind.OUTPATIENT
    assert coverage.claimed == Decimal(1_950_000)
    assert coverage.covered == Decimal(1_100_000)
    assert coverage.approved == Decimal(880_000)
    assert _codes(coverage) == [AdjustmentCode.LINE_EXCLUDED, AdjustmentCode.COPAY]
    assert coverage.lines[4].covered == 0
    assert coverage.lines[4].exclusion_clause_id == "SK-5.1"
    assert coverage.benefit_clauses == ("SK-4.3",)


def test_outpatient_cost_above_the_visit_cap_is_capped_before_copay() -> None:
    coverage = compute_coverage(_hospital(_line(2_000_000, "MED-EXAM-OUT")), SK)

    assert coverage.covered == Decimal(1_500_000)
    assert coverage.approved == Decimal(1_200_000)
    assert AdjustmentCode.OUTPATIENT_CAP in _codes(coverage)


def test_outpatient_cost_exactly_at_the_visit_cap_is_not_capped() -> None:
    coverage = compute_coverage(_hospital(_line(1_500_000, "MED-EXAM-OUT")), SK)

    assert coverage.covered == Decimal(1_500_000)
    assert AdjustmentCode.OUTPATIENT_CAP not in _codes(coverage)


@pytest.mark.parametrize(
    ("covered", "approved"), [(333_333, 266_666), (333_332, 266_666), (1_200_000, 960_000)]
)
def test_copay_rounds_to_the_nearest_dong(covered: int, approved: int) -> None:
    coverage = compute_coverage(_hospital(_line(covered, "MED-EXAM-OUT")), SK)

    assert coverage.approved == Decimal(approved)


def test_outpatient_visits_do_not_feed_near_limit() -> None:
    """Trần ngoại trú nhỏ: hóa đơn khám bình thường hay sát trần (H3: 1.350.000 trên 1.500.000 = 90%)."""
    coverage = compute_coverage(_hospital(_line(1_350_000, "MED-EXAM-OUT")), SK)

    assert coverage.usages == ()


# Nội trú


def test_inpatient_within_every_cap_is_paid_in_full_like_h1() -> None:
    invoice = _hospital(
        _line(4_500_000, "MED-ROOM-STD", qty=3),
        _line(13_500_000, "MED-APPX-LAP"),
        _line(2_400_000, "MED-CT-ABD"),
        _line(288_000, "MED-CEF-1G", qty=6),
        _line(1_150_000),
        end=date(2026, 11, 6),
    )

    coverage = compute_coverage(invoice, SK)

    assert coverage.kind is ClaimKind.INPATIENT
    assert coverage.covered == coverage.approved == coverage.claimed == Decimal(21_838_000)
    assert coverage.adjustments == ()
    assert coverage.benefit_clauses == ("SK-4.1", "SK-4.2")


def test_inpatient_is_cut_to_the_remaining_annual_limit_like_e2() -> None:
    invoice = _hospital(_line(7_500_000, "MED-ROOM-STD", qty=5), _line(7_500_000, "MED-CT-ABD"))

    coverage = compute_coverage(invoice, SK, inpatient_used=Decimal(92_000_000))

    assert coverage.covered == coverage.approved == Decimal(8_000_000)
    assert _codes(coverage) == [AdjustmentCode.ANNUAL_LIMIT]


def test_inpatient_with_the_annual_limit_used_up_covers_nothing() -> None:
    invoice = _hospital(_line(3_000_000, "MED-ROOM-STD", qty=2))

    coverage = compute_coverage(invoice, SK, inpatient_used=Decimal(100_000_000))

    assert coverage.covered == coverage.approved == 0


def test_stay_over_several_days_is_inpatient_even_without_a_bed_line() -> None:
    coverage = compute_coverage(_hospital(_line(900_000, "MED-CT-ABD"), end=date(2026, 11, 5)), SK)

    assert coverage.kind is ClaimKind.INPATIENT
    assert coverage.approved == Decimal(900_000)


@pytest.mark.parametrize(
    ("amount", "days", "covered"),
    [(6_000_000, 3, 6_000_000), (6_000_003, 3, 6_000_000), (122_000_000, 61, 120_000_000)],
)
def test_bed_is_capped_per_day_and_at_sixty_days(amount: int, days: int, covered: int) -> None:
    coverage = compute_coverage(_hospital(_line(amount, "MED-ROOM-STD", qty=days)), SK)

    assert coverage.lines[0].covered == Decimal(covered)
    assert (AdjustmentCode.BED_CAP in _codes(coverage)) is (amount != covered)


@pytest.mark.parametrize(("amount", "covered"), [(50_000_000, 50_000_000), (50_000_001, 50_000_000)])
def test_surgery_is_capped_per_event(amount: int, covered: int) -> None:
    invoice = _hospital(_line(amount, "MED-DISC-SURG"), end=date(2026, 11, 5))

    coverage = compute_coverage(invoice, SK)

    assert coverage.lines[0].covered == Decimal(covered)
    assert (AdjustmentCode.SURGERY_CAP in _codes(coverage)) is (amount != covered)
    [usage] = coverage.usages
    assert (usage.usage.claimed, usage.clause_id) == (Decimal(amount), "SK-4.2")


def test_classified_code_decides_the_category_of_an_unprinted_line() -> None:
    invoice = _hospital(_line(60_000_000), end=date(2026, 11, 5))

    coverage = compute_coverage(invoice, SK, classified_item_codes={0: "MED-DISC-SURG"})

    line = coverage.lines[0]
    assert (line.item_code, line.code_source, line.category) == (
        "MED-DISC-SURG",
        CodeSource.CLASSIFIED,
        LineCategory.SURGERY,
    )
    assert line.covered == Decimal(50_000_000)


def test_printed_code_is_reported_as_printed() -> None:
    coverage = compute_coverage(_hospital(_line(150_000, "MED-EXAM-OUT")), SK)

    assert coverage.lines[0].code_source is CodeSource.PRINTED


# Xe


def test_motor_pays_total_with_vat_minus_deductible_like_m1() -> None:
    invoice = _garage(
        _line(6_800_000, "AUTO-HEAD-VIOS", vat=VatRate.TEN),
        _line(4_200_000, "AUTO-BUMP-VIOS", vat=VatRate.TEN),
        _line(3_000_000, "AUTO-PAINT-PANEL", qty=2, vat=VatRate.TEN),
        _line(818_182, vat=VatRate.TEN),
        total=16_300_000,
    )

    coverage = compute_coverage(invoice, XE)

    assert coverage.kind is ClaimKind.MOTOR
    assert coverage.covered == coverage.claimed == Decimal(16_300_000)
    assert coverage.approved == Decimal(15_800_000)
    assert _codes(coverage) == [AdjustmentCode.DEDUCTIBLE]
    assert coverage.benefit_clauses == ("XE-2.1", "XE-3.1")


def test_motor_deductible_larger_than_the_cost_leaves_nothing() -> None:
    coverage = compute_coverage(_garage(_line(300_000, vat=None), total=300_000), XE)

    assert coverage.covered == Decimal(300_000)
    assert coverage.approved == 0


def test_motor_wear_and_tear_line_is_excluded() -> None:
    invoice = _garage(_line(2_000_000, vat=None), _line(1_000_000, vat=None), total=3_000_000)

    coverage = compute_coverage(invoice, XE, exclusions={1: "XE-5.4"})

    assert coverage.covered == Decimal(2_000_000)
    assert coverage.approved == Decimal(1_500_000)


# Chung


def test_covered_never_exceeds_the_printed_total() -> None:
    coverage = compute_coverage(_hospital(_line(900_000, "MED-EXAM-OUT"), total=700_000), SK)

    assert coverage.covered == Decimal(700_000)
    assert AdjustmentCode.TOTAL_CAP in _codes(coverage)


def test_missing_total_or_line_amount_is_a_programming_error() -> None:
    with pytest.raises(ValueError, match="total_amount"):
        compute_coverage(InvoiceExtraction(invoice_type=InvoiceType.HOSPITAL), SK)
    unreadable = InvoiceExtraction(
        invoice_type=InvoiceType.HOSPITAL, line_items=(LineItem(description="x"),), total_amount=Decimal(1)
    )
    with pytest.raises(ValueError, match="dòng 0"):
        compute_coverage(unreadable, SK)
