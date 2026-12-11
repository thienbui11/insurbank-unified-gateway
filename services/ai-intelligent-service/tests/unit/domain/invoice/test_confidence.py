"""Phân loại tình huống kiểm tra của từng trường trọng yếu."""

from dataclasses import replace
from decimal import Decimal

from insurbank_ai.domain.invoice.confidence import CONFIDENCE_FIELDS, CheckSituation, field_situations
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.validation import validate_detailed
from insurbank_ai.domain.invoice.verification import (
    FieldMismatch,
    VerificationResult,
    VerificationStatus,
)

_NOT_ELIGIBLE = VerificationResult(VerificationStatus.NOT_ELIGIBLE)
_VERIFIED = VerificationResult(VerificationStatus.VERIFIED)


def _situations(
    extraction: InvoiceExtraction, verification: VerificationResult = _NOT_ELIGIBLE
) -> dict[str, CheckSituation]:
    return field_situations(extraction, validate_detailed(extraction), verification)


def test_buyer_name_is_unchecked(clean_hospital: InvoiceExtraction) -> None:
    assert _situations(clean_hospital, _VERIFIED)["buyer_name"] is CheckSituation.UNCHECKED


def test_every_confidence_field_is_classified(clean_hospital: InvoiceExtraction) -> None:
    assert tuple(_situations(clean_hospital)) == CONFIDENCE_FIELDS


def test_missing_wins_over_everything(clean_hospital: InvoiceExtraction) -> None:
    # Thiếu tổng tiền, nhưng cơ quan thuế vẫn báo lệch đúng trường này: MISSING vẫn thắng.
    broken = replace(clean_hospital, total_amount=None)
    mismatch = VerificationResult(
        VerificationStatus.MISMATCH, (FieldMismatch("total_amount", "21838000", "?"),)
    )

    assert _situations(broken, mismatch)["total_amount"] is CheckSituation.MISSING


def test_blank_string_counts_as_missing(clean_hospital: InvoiceExtraction) -> None:
    blank = replace(clean_hospital, buyer_name="   ")

    assert _situations(blank)["buyer_name"] is CheckSituation.MISSING


def test_total_cross_checked_when_words_check_passes(clean_hospital: InvoiceExtraction) -> None:
    assert _situations(clean_hospital)["total_amount"] is CheckSituation.CROSS_CHECKED


def test_total_not_cross_checked_without_any_cross_input(clean_hospital: InvoiceExtraction) -> None:
    bare = replace(clean_hospital, subtotal=None, vat_amount=None, amount_in_words=None, line_items=())

    assert _situations(bare)["total_amount"] is CheckSituation.UNCHECKED


def test_symbol_format_only_when_not_verified(clean_hospital: InvoiceExtraction) -> None:
    unavailable = VerificationResult(VerificationStatus.UNAVAILABLE)

    assert _situations(clean_hospital, unavailable)["invoice_symbol"] is CheckSituation.FORMAT_ONLY


def test_verified_invoice_no_is_cross_checked(clean_hospital: InvoiceExtraction) -> None:
    assert _situations(clean_hospital)["invoice_no"] is CheckSituation.UNCHECKED
    assert _situations(clean_hospital, _VERIFIED)["invoice_no"] is CheckSituation.CROSS_CHECKED


def test_not_found_flags_key_fields(clean_hospital: InvoiceExtraction) -> None:
    result = _situations(clean_hospital, VerificationResult(VerificationStatus.NOT_FOUND))

    flagged = {name for name, s in result.items() if s is CheckSituation.FLAGGED}
    assert flagged == {"seller_tax_code", "invoice_symbol", "invoice_no"}


def test_mismatch_flags_only_mismatched_fields(clean_hospital: InvoiceExtraction) -> None:
    mismatch = VerificationResult(
        VerificationStatus.MISMATCH, (FieldMismatch("total_amount", "21838000", "21838001"),)
    )

    result = _situations(clean_hospital, mismatch)

    assert {name for name, s in result.items() if s is CheckSituation.FLAGGED} == {"total_amount"}
    assert result["issue_date"] is CheckSituation.CROSS_CHECKED


def test_finding_on_field_flags_it(clean_hospital: InvoiceExtraction) -> None:
    wrong = replace(clean_hospital, vat_amount=Decimal(5))

    result = _situations(wrong)

    assert result["vat_amount"] is CheckSituation.FLAGGED
