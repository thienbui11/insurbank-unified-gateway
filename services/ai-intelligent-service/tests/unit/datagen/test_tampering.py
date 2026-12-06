"""Mỗi phép giả mạo lọt đúng các bất biến ghi trong bảng EXPECTED_FINDINGS, không hơn không kém."""

import random
from dataclasses import replace
from decimal import Decimal

import pytest

from evals.datagen import fixtures
from evals.datagen.spec import EXPECTED_FINDINGS, InvoiceSpec, TamperKind
from evals.datagen.tampering import TAMPERS, total_overwrite, unknown_seller, vat
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType
from insurbank_ai.domain.invoice.validation import validate


@pytest.fixture(scope="module")
def clean_invoices(calibration_specs: list[InvoiceSpec]) -> list[InvoiceExtraction]:
    return [spec.invoice for spec in calibration_specs if not spec.labels.tampering][:60]


def _applicable(kind: TamperKind, invoice: InvoiceExtraction) -> bool:
    return kind is not TamperKind.VAT or invoice.invoice_type is InvoiceType.GARAGE


@pytest.mark.parametrize("kind", list(TAMPERS), ids=str)
def test_tamper_triggers_exactly_the_expected_findings(
    kind: TamperKind, clean_invoices: list[InvoiceExtraction]
) -> None:
    for index, invoice in enumerate(i for i in clean_invoices if _applicable(kind, i)):
        tampered, record = TAMPERS[kind](invoice, random.Random(index))
        codes = tuple(dict.fromkeys(f.code for f in validate(tampered)))
        assert codes == EXPECTED_FINDINGS[kind], (kind, index)
        assert record.kind is kind
        assert record.original, "Phép giả mạo phải đổi ít nhất một trường"


@pytest.mark.parametrize("kind", list(TAMPERS), ids=str)
def test_tamper_is_pure_and_deterministic(kind: TamperKind, clean_invoices: list[InvoiceExtraction]) -> None:
    invoice = next(i for i in clean_invoices if _applicable(kind, i))
    snapshot = replace(invoice)
    first = TAMPERS[kind](invoice, random.Random(42))
    second = TAMPERS[kind](invoice, random.Random(42))
    assert first == second
    assert invoice == snapshot


def test_original_records_values_before_tampering(clean_invoices: list[InvoiceExtraction]) -> None:
    invoice = clean_invoices[0]
    tampered, record = total_overwrite(invoice, random.Random(3))
    assert record.original == {"total_amount": str(int(invoice.total_amount or 0))}
    assert (tampered.total_amount or 0) > (invoice.total_amount or 0)
    assert tampered.amount_in_words == invoice.amount_in_words


def test_total_overwrite_refuses_all_nines(clean_invoices: list[InvoiceExtraction]) -> None:
    invoice = replace(clean_invoices[0], total_amount=Decimal(999_999))
    with pytest.raises(ValueError, match="chữ số 9"):
        total_overwrite(invoice, random.Random(0))


def test_vat_tamper_refuses_tax_exempt_invoice(clean_invoices: list[InvoiceExtraction]) -> None:
    hospital = next(i for i in clean_invoices if i.invoice_type is InvoiceType.HOSPITAL)
    with pytest.raises(ValueError, match="KCT"):
        vat(hospital, random.Random(0))


def test_unknown_seller_uses_tax_code_outside_catalogue(clean_invoices: list[InvoiceExtraction]) -> None:
    known = {seller.tax_code for seller in fixtures.load_sellers()}
    tampered, record = unknown_seller(clean_invoices[0], random.Random(5))
    assert tampered.seller_tax_code not in known
    assert (tampered.seller_tax_code or "").startswith("0399")
    assert set(record.original) == {"seller_tax_code"}
