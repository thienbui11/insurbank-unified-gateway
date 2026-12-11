"""Bộ kiểm tra cứng: mỗi mã có ít nhất một test kích hoạt, mỗi hóa đơn sạch không kích hoạt mã nào."""

import unicodedata
from dataclasses import replace
from datetime import date, timedelta
from decimal import Decimal

import pytest

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, LineItem, VatRate
from insurbank_ai.domain.invoice.validation import (
    ISSUE_DATE_GRACE_DAYS,
    CheckKind,
    FindingCode,
    validate,
    validate_detailed,
)


def _codes(extraction: InvoiceExtraction) -> set[FindingCode]:
    return {finding.code for finding in validate(extraction)}


def _with_line(extraction: InvoiceExtraction, index: int, **changes: object) -> InvoiceExtraction:
    lines = list(extraction.line_items)
    lines[index] = replace(lines[index], **changes)  # type: ignore[arg-type]
    return replace(extraction, line_items=tuple(lines))


@pytest.mark.parametrize("fixture", ["clean_hospital", "clean_garage", "clean_handwritten_slip"])
def test_should_find_nothing_on_clean_documents(fixture: str, request: pytest.FixtureRequest) -> None:
    assert validate(request.getfixturevalue(fixture)) == ()


def test_should_not_check_e_invoice_fields_on_handwritten_slip(
    clean_handwritten_slip: InvoiceExtraction,
) -> None:
    slip = replace(clean_handwritten_slip, invoice_symbol="viết tay", seller_tax_code=None)

    assert _codes(slip) == set()


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("invoice_symbol", None),
        ("invoice_no", "   "),
        ("issue_date", None),
        ("seller_tax_code", None),
        ("line_items", ()),
        ("total_amount", None),
        ("amount_in_words", ""),
        ("plate_number", None),
    ],
)
def test_should_report_missing_required_field_without_raising(
    clean_garage: InvoiceExtraction, field: str, value: object
) -> None:
    findings = validate(replace(clean_garage, **{field: value}))  # type: ignore[arg-type]

    assert [(f.code, f.field) for f in findings] == [(FindingCode.MISSING_REQUIRED_FIELD, field)]


def test_hospital_does_not_require_plate_number(clean_hospital: InvoiceExtraction) -> None:
    assert clean_hospital.plate_number is None
    assert validate(clean_hospital) == ()


def test_should_require_plate_and_seller_on_handwritten_slip(
    clean_handwritten_slip: InvoiceExtraction,
) -> None:
    slip = replace(clean_handwritten_slip, plate_number=None, seller_name=None)

    assert [f.field for f in validate(slip)] == ["seller_name", "plate_number"]


@pytest.mark.parametrize("tax_code", ["031987654", "03198765431", "0319876543-12", "MST0319876543"])
def test_should_flag_malformed_tax_code(clean_hospital: InvoiceExtraction, tax_code: str) -> None:
    assert _codes(replace(clean_hospital, seller_tax_code=tax_code)) == {FindingCode.INVALID_TAX_CODE_FORMAT}


def test_should_accept_branch_tax_code(clean_hospital: InvoiceExtraction) -> None:
    assert validate(replace(clean_hospital, seller_tax_code="0319876543-001")) == ()


@pytest.mark.parametrize("symbol", ["1C22TAA", "2C26TAP", "1K23TYY", "6K22NAB"])
def test_should_accept_symbols_from_circular_78(clean_hospital: InvoiceExtraction, symbol: str) -> None:
    assert validate(replace(clean_hospital, invoice_symbol=symbol)) == ()


@pytest.mark.parametrize(
    "symbol", ["C26TAA", "7C26TAA", "1X26TAA", "1C2TAA", "1C26XAA", "1C26Taa", "1C26TA1"]
)
def test_should_flag_malformed_invoice_symbol(clean_hospital: InvoiceExtraction, symbol: str) -> None:
    assert _codes(replace(clean_hospital, invoice_symbol=symbol)) == {
        FindingCode.INVALID_INVOICE_SYMBOL_FORMAT
    }


def test_should_flag_line_whose_quantity_times_price_differs_from_amount(
    clean_hospital: InvoiceExtraction,
) -> None:
    # Kẻ giả mạo cẩn thận: sửa thành tiền dòng 2 rồi cộng lại tiền hàng, tổng và chữ cho khớp.
    tampered = _with_line(clean_hospital, 1, amount=Decimal(15_500_000))
    tampered = replace(
        tampered,
        subtotal=Decimal(23_838_000),
        total_amount=Decimal(23_838_000),
        amount_in_words="Hai mươi ba triệu tám trăm ba mươi tám nghìn đồng",
    )

    findings = validate(tampered)

    assert [(f.code, f.field, f.expected, f.actual) for f in findings] == [
        (FindingCode.LINE_ARITHMETIC_MISMATCH, "line_items[1].amount", "13500000", "15500000")
    ]


def test_should_flag_subtotal_that_differs_from_line_sum(clean_garage: InvoiceExtraction) -> None:
    # Sửa cộng tiền hàng, thuế và tổng tính lại theo số mới: chỉ lệch tổng các dòng.
    tampered = replace(
        clean_garage,
        subtotal=Decimal(14_400_000),
        vat_amount=Decimal(1_440_000),
        total_amount=Decimal(15_840_000),
        amount_in_words="Mười lăm triệu tám trăm bốn mươi nghìn đồng",
    )

    assert _codes(tampered) == {FindingCode.LINE_SUM_MISMATCH}


def test_should_flag_vat_that_differs_from_rate_times_subtotal(clean_garage: InvoiceExtraction) -> None:
    tampered = replace(
        clean_garage,
        vat_amount=Decimal(2_240_000),
        total_amount=Decimal(14_640_000),
        amount_in_words="Mười bốn triệu sáu trăm bốn mươi nghìn đồng",
    )

    assert _codes(tampered) == {FindingCode.VAT_MISMATCH}


def test_should_compute_vat_per_rate_group_on_mixed_rate_invoice(clean_garage: InvoiceExtraction) -> None:
    # Dòng công 5%: 11.000.000 × 10% + 1.400.000 × 5% = 1.100.000 + 70.000.
    mixed = _with_line(clean_garage, 2, vat_rate=VatRate.FIVE)
    mixed = replace(
        mixed,
        vat_amount=Decimal(1_170_000),
        total_amount=Decimal(13_570_000),
        amount_in_words="Mười ba triệu năm trăm bảy mươi nghìn đồng",
    )

    assert validate(mixed) == ()
    assert _codes(
        replace(
            mixed,
            vat_amount=Decimal(1_240_000),
            total_amount=Decimal(13_640_000),
            amount_in_words="Mười ba triệu sáu trăm bốn mươi nghìn đồng",
        )
    ) == {FindingCode.VAT_MISMATCH}


def test_should_flag_h4_style_total_overwrite_twice(clean_hospital: InvoiceExtraction) -> None:
    # Ca H4: chỉ chữ số đầu của tổng bị tô; tiền hàng và chữ giữ nguyên.
    h4 = replace(
        clean_hospital,
        subtotal=Decimal(12_250_000),
        total_amount=Decimal(42_250_000),
        amount_in_words="Mười hai triệu hai trăm năm mươi nghìn đồng",
        line_items=(
            LineItem(
                quantity=Decimal(1),
                unit_price=Decimal(12_250_000),
                amount=Decimal(12_250_000),
                vat_rate=VatRate.KCT,
            ),
        ),
    )

    findings = validate(h4)

    assert [(f.code, f.expected, f.actual) for f in findings] == [
        (FindingCode.TOTAL_MISMATCH, "12250000", "42250000"),
        (FindingCode.AMOUNT_WORDS_DIGITS_MISMATCH, "42250000", "12250000"),
    ]


def test_should_flag_words_that_disagree_with_digits(clean_hospital: InvoiceExtraction) -> None:
    tampered = replace(clean_hospital, amount_in_words="Hai mươi mốt triệu tám trăm ba mươi nghìn đồng")

    assert _codes(tampered) == {FindingCode.AMOUNT_WORDS_DIGITS_MISMATCH}


def test_should_flag_unreadable_words(clean_hospital: InvoiceExtraction) -> None:
    assert _codes(replace(clean_hospital, amount_in_words="Hai mươi mốt củ")) == {
        FindingCode.AMOUNT_WORDS_UNPARSEABLE
    }


def test_should_skip_total_check_when_taxable_invoice_has_no_vat_read(
    clean_garage: InvoiceExtraction,
) -> None:
    assert validate(replace(clean_garage, vat_amount=None)) == ()


@pytest.mark.parametrize(
    ("changes", "field"),
    [
        ({"service_start": date(2026, 11, 8)}, "service_end"),
        ({"issue_date": date(2026, 11, 3)}, "issue_date"),
        ({"issue_date": date(2026, 11, 7) + timedelta(days=ISSUE_DATE_GRACE_DAYS + 1)}, "issue_date"),
    ],
)
def test_should_flag_inconsistent_dates(
    clean_garage: InvoiceExtraction, changes: dict[str, date], field: str
) -> None:
    findings = validate(replace(clean_garage, **changes))  # type: ignore[arg-type]

    assert {(f.code, f.field) for f in findings} == {(FindingCode.DATE_INCONSISTENT, field)}


def test_should_accept_issue_date_on_last_day_of_grace(clean_garage: InvoiceExtraction) -> None:
    last_day = date(2026, 11, 7) + timedelta(days=ISSUE_DATE_GRACE_DAYS)

    assert validate(replace(clean_garage, issue_date=last_day)) == ()


def test_should_treat_decomposed_unicode_like_composed(clean_hospital: InvoiceExtraction) -> None:
    words = unicodedata.normalize("NFD", clean_hospital.amount_in_words or "")

    assert validate(replace(clean_hospital, amount_in_words=words)) == ()


def test_should_never_modify_the_extraction(clean_garage: InvoiceExtraction) -> None:
    tampered = replace(clean_garage, total_amount=Decimal(99_000_000))
    before = repr(tampered)

    validate(tampered)

    assert repr(tampered) == before


def test_checks_run_skips_line_sum_without_subtotal(clean_hospital: InvoiceExtraction) -> None:
    assert CheckKind.LINE_SUM in validate_detailed(clean_hospital).checks_run

    outcome = validate_detailed(replace(clean_hospital, subtotal=None))

    assert CheckKind.LINE_SUM not in outcome.checks_run


def test_validate_equals_detailed_findings_on_all_golden_specs() -> None:
    from evals.datagen import golden

    specs = golden.build_golden_specs()

    assert specs
    for spec in specs:
        assert validate(spec.invoice) == validate_detailed(spec.invoice).findings
