"""Registry HĐĐT giả lập: giữ giá trị gốc của hóa đơn bị sửa, bỏ phiếu viết tay và MST lạ."""

from dataclasses import replace

from evals.datagen import calibration
from evals.datagen.registry import build_registry, registry_entry
from evals.datagen.spec import InvoiceSpec, TamperKind


def test_tampered_invoice_keeps_original_total(golden_by_case: dict[str, InvoiceSpec]) -> None:
    entry = registry_entry(golden_by_case["H4"])
    assert entry is not None
    assert entry["total_amount"] == 12_250_000
    assert golden_by_case["H4"].invoice.total_amount == 42_250_000


def test_handwritten_slip_is_not_registered(golden_by_case: dict[str, InvoiceSpec]) -> None:
    assert registry_entry(golden_by_case["M3"]) is None


def test_unknown_tax_code_is_not_registered(calibration_specs: list[InvoiceSpec]) -> None:
    spec = next(s for s in calibration_specs if TamperKind.UNKNOWN_TAX_CODE in s.labels.kinds)
    assert registry_entry(spec) is None


def test_resubmitted_invoice_appears_once(golden_by_case: dict[str, InvoiceSpec]) -> None:
    h3 = golden_by_case["H3"]
    resubmitted = replace(h3, doc_id="golden-H3-again")
    entries = build_registry([h3, resubmitted])
    assert len(entries) == 1


def test_golden_registry_has_one_entry_per_e_invoice(golden_specs: list[InvoiceSpec]) -> None:
    entries = build_registry(golden_specs)
    assert len(entries) == 11  # 12 ca trừ phiếu viết tay M3
    assert all(set(e) >= {"seller_tax_code", "invoice_symbol", "invoice_no", "total_amount"} for e in entries)


def test_registry_dates_and_totals_are_json_friendly() -> None:
    for entry in build_registry(calibration.generate(seed=3, count=20)):
        assert isinstance(entry["total_amount"], int)
        assert isinstance(entry["issue_date"], str)
