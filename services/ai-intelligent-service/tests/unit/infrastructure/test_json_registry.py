"""Sổ đăng ký JSON giả lập: khớp, lệch, không có, thiếu khóa, phiếu viết tay, file hỏng."""

import json
from dataclasses import replace
from datetime import date
from decimal import Decimal
from pathlib import Path

import pytest

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType
from insurbank_ai.domain.invoice.verification import VerificationStatus
from insurbank_ai.infrastructure.einvoice.json_registry import JsonEInvoiceRegistry

_ENTRY = {
    "seller_tax_code": "0319876543",
    "invoice_symbol": "2C26TAP",
    "invoice_no": "00012873",
    "issue_date": "2026-10-05",
    "total_amount": 21838000,
    "lookup_code": "AP2026-7KQ9X1",
}


@pytest.fixture
def registry(tmp_path: Path) -> JsonEInvoiceRegistry:
    path = tmp_path / "einvoice_registry.json"
    path.write_text(json.dumps({"entries": [_ENTRY]}), encoding="utf-8")
    return JsonEInvoiceRegistry(path)


@pytest.fixture
def invoice() -> InvoiceExtraction:
    return InvoiceExtraction(
        invoice_type=InvoiceType.HOSPITAL,
        invoice_symbol="2C26TAP",
        invoice_no="00012873",
        issue_date=date(2026, 10, 5),
        seller_tax_code="0319876543",
        total_amount=Decimal("21838000"),
    )


async def test_exact_match_is_verified(registry: JsonEInvoiceRegistry, invoice: InvoiceExtraction) -> None:
    assert (await registry.verify(invoice)).status is VerificationStatus.VERIFIED


async def test_total_differs_is_mismatch_with_registered_and_read(
    registry: JsonEInvoiceRegistry, invoice: InvoiceExtraction
) -> None:
    result = await registry.verify(replace(invoice, total_amount=Decimal("28838000")))
    assert result.status is VerificationStatus.MISMATCH
    (m,) = result.mismatches
    assert (m.field, m.registered, m.read) == ("total_amount", "21838000", "28838000")


async def test_date_differs_is_mismatch(registry: JsonEInvoiceRegistry, invoice: InvoiceExtraction) -> None:
    result = await registry.verify(replace(invoice, issue_date=date(2026, 10, 6)))
    assert [(m.field, m.registered, m.read) for m in result.mismatches] == [
        ("issue_date", "2026-10-05", "2026-10-06")
    ]


async def test_unknown_key_is_not_found(registry: JsonEInvoiceRegistry, invoice: InvoiceExtraction) -> None:
    result = await registry.verify(replace(invoice, seller_tax_code="0100000000"))
    assert result.status is VerificationStatus.NOT_FOUND


async def test_missing_key_field_is_not_found_with_detail(
    registry: JsonEInvoiceRegistry, invoice: InvoiceExtraction
) -> None:
    result = await registry.verify(replace(invoice, invoice_no=None))
    assert result.status is VerificationStatus.NOT_FOUND
    assert result.detail is not None
    assert "invoice_no" in result.detail


async def test_handwritten_slip_is_not_eligible(registry: JsonEInvoiceRegistry) -> None:
    slip = InvoiceExtraction(invoice_type=InvoiceType.REPAIR_SLIP_HANDWRITTEN, total_amount=Decimal(500000))
    assert (await registry.verify(slip)).status is VerificationStatus.NOT_ELIGIBLE


async def test_surrounding_whitespace_on_read_value_is_ignored(
    registry: JsonEInvoiceRegistry, invoice: InvoiceExtraction
) -> None:
    result = await registry.verify(replace(invoice, invoice_no=" 00012873 "))
    assert result.status is VerificationStatus.VERIFIED


async def test_missing_or_corrupt_file_is_unavailable(tmp_path: Path, invoice: InvoiceExtraction) -> None:
    corrupt = tmp_path / "bad.json"
    corrupt.write_text("{not json", encoding="utf-8")
    for path in (None, tmp_path / "absent.json", corrupt):
        result = await JsonEInvoiceRegistry(path).verify(invoice)
        assert result.status is VerificationStatus.UNAVAILABLE
