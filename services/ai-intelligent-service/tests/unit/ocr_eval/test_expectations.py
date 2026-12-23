"""Mã kỳ vọng suy từ cấu tạo đặc tả; một test đối chiếu độc lập với bước tra cứu thật."""

import asyncio
from dataclasses import replace
from pathlib import Path

import pytest

from evals.datagen import golden
from evals.datagen.build import DatasetSet, build
from evals.datagen.registry import build_registry
from evals.datagen.spec import InvoiceSpec, Tampering, TamperKind
from evals.ocr.dataset import load_dataset
from evals.ocr.expectations import DETECTABLE, expected_codes
from insurbank_ai.domain.invoice.validation import FindingCode
from insurbank_ai.domain.invoice.verification import verification_findings
from insurbank_ai.infrastructure.einvoice.json_registry import JsonEInvoiceRegistry

EINVOICE_CODES = {FindingCode.EINVOICE_NOT_FOUND, FindingCode.EINVOICE_MISMATCH}


def test_unknown_tax_code_expects_not_found(specs: dict[str, InvoiceSpec]) -> None:
    h1 = specs["H1"]
    labels = replace(h1.labels, tampering=(Tampering(TamperKind.UNKNOWN_TAX_CODE),), expected_findings=())
    spec = replace(h1, labels=labels)
    assert expected_codes(spec) == {FindingCode.EINVOICE_NOT_FOUND}


def test_total_overwrite_expects_mismatch_too(specs: dict[str, InvoiceSpec]) -> None:
    assert expected_codes(specs["H4"]) == {
        FindingCode.TOTAL_MISMATCH,
        FindingCode.AMOUNT_WORDS_DIGITS_MISMATCH,
        FindingCode.EINVOICE_MISMATCH,
    }


def test_clean_invoice_expects_nothing(specs: dict[str, InvoiceSpec]) -> None:
    assert expected_codes(specs["H1"]) == frozenset()


def test_duplicate_invoice_no_stays_undetectable(specs: dict[str, InvoiceSpec]) -> None:
    assert TamperKind.DUPLICATE_INVOICE_NO not in DETECTABLE
    assert TamperKind.UNKNOWN_TAX_CODE in DETECTABLE
    assert expected_codes(specs["H3"]) == frozenset()


def test_handwritten_slip_is_not_expected_to_be_missing_from_registry() -> None:
    slips = [
        s for s in golden.build_golden_specs() if s.invoice.invoice_type.value == "REPAIR_SLIP_HANDWRITTEN"
    ]
    assert slips
    assert all(FindingCode.EINVOICE_NOT_FOUND not in expected_codes(s) for s in slips)


@pytest.mark.parametrize("name", [DatasetSet.GOLDEN, DatasetSet.CALIBRATION, DatasetSet.DEMO])
def test_expected_codes_agree_with_real_lookup_on_perfect_reading(name: DatasetSet, tmp_path: Path) -> None:
    """Đọc hoàn hảo rồi tra sổ thật: mã EINVOICE_* phải đúng bằng phần giao của `expected_codes`."""
    dataset = load_dataset(build(name, seed=20261115, count=300, out=tmp_path, render=False).directory)
    registry = JsonEInvoiceRegistry(dataset.directory / "einvoice_registry.json")
    assert build_registry(d.spec for d in dataset.documents)
    for doc in dataset.documents:
        found = {f.code for f in verification_findings(asyncio.run(registry.verify(doc.truth)))}
        assert found - {FindingCode.EINVOICE_UNAVAILABLE} == expected_codes(doc.spec) & EINVOICE_CODES, (
            doc.doc_id
        )
