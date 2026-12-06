"""Tập calibration: đúng tỷ lệ đã chốt, tất định theo seed, và nhãn khớp bộ kiểm tra tuần 5."""

from collections import Counter

import pytest

from evals.datagen import calibration
from evals.datagen.spec import InvoiceSpec, QualityProfile, TamperKind, check_spec, dump_spec
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.domain.invoice.validation import validate


def test_should_generate_requested_count_with_unique_ids(calibration_specs: list[InvoiceSpec]) -> None:
    assert len(calibration_specs) == calibration.DEFAULT_COUNT
    assert len({spec.doc_id for spec in calibration_specs}) == calibration.DEFAULT_COUNT


def test_should_follow_agreed_ratios(calibration_specs: list[InvoiceSpec]) -> None:
    types = Counter(spec.invoice.invoice_type for spec in calibration_specs)
    profiles = Counter(spec.labels.quality_profile for spec in calibration_specs)
    tampered = [spec for spec in calibration_specs if spec.labels.tampering]
    kinds = Counter(kind for spec in tampered for kind in spec.labels.kinds)

    assert types == {InvoiceType.HOSPITAL: 180, InvoiceType.GARAGE: 120}
    assert profiles == {QualityProfile.CLEAN: 90, QualityProfile.PHONE: 150, QualityProfile.POOR: 60}
    assert len(tampered) == 150
    assert set(kinds) == set(calibration.CALIBRATION_KINDS)
    assert max(kinds.values()) - min(kinds.values()) <= 1
    assert all(len(spec.labels.tampering) == 1 for spec in tampered)


def test_vat_tampering_only_on_taxable_invoices(calibration_specs: list[InvoiceSpec]) -> None:
    for spec in calibration_specs:
        if TamperKind.VAT in spec.labels.kinds:
            assert any(line.vat_rate and line.vat_rate.is_taxable for line in spec.invoice.line_items)


def test_should_be_deterministic_for_a_seed() -> None:
    first = [dump_spec(spec) for spec in calibration.generate(seed=7, count=30)]
    again = [dump_spec(spec) for spec in calibration.generate(seed=7, count=30)]
    other = [dump_spec(spec) for spec in calibration.generate(seed=8, count=30)]
    assert first == again
    assert first != other


def test_every_spec_is_internally_consistent(calibration_specs: list[InvoiceSpec]) -> None:
    errors = {spec.doc_id: e for spec in calibration_specs if (e := check_spec(spec))}
    assert errors == {}


def test_validator_findings_equal_labels_for_every_document(calibration_specs: list[InvoiceSpec]) -> None:
    """Nhãn không lấy từ bộ kiểm tra, nên khớp ở đây là bằng chứng độc lập cho cả hai phía."""
    mismatches = {
        spec.doc_id: (spec.labels.expected_findings, codes)
        for spec in calibration_specs
        if (codes := tuple(dict.fromkeys(f.code for f in validate(spec.invoice))))
        != spec.labels.expected_findings
    }
    assert mismatches == {}


@pytest.mark.parametrize("count", [1, 7, 13])
def test_small_counts_still_produce_exact_totals(count: int) -> None:
    specs = calibration.generate(seed=1, count=count)
    assert len(specs) == count
    assert sum(1 for s in specs if s.labels.tampering) == count // 2
