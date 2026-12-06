"""Đặc tả hóa đơn: JSON khứ hồi không mất thông tin, và `check_spec` bắt được đặc tả tự mâu thuẫn."""

import json
from dataclasses import replace
from decimal import Decimal

from evals.datagen.spec import (
    EXPECTED_FINDINGS,
    WEEK5_DETECTABLE,
    InvoiceSpec,
    TamperKind,
    check_spec,
    dump_spec,
    expected_findings_for,
    spec_from_dict,
)
from insurbank_ai.domain.invoice.validation import FindingCode


def test_should_round_trip_every_golden_and_calibration_spec(
    golden_specs: list[InvoiceSpec], calibration_specs: list[InvoiceSpec]
) -> None:
    for spec in [*golden_specs, *calibration_specs[:40]]:
        text = dump_spec(spec)
        restored = spec_from_dict(json.loads(text))
        assert restored == spec, spec.doc_id
        assert dump_spec(restored) == text


def test_dump_spec_is_stable_text_with_trailing_newline(golden_by_case: dict[str, InvoiceSpec]) -> None:
    text = dump_spec(golden_by_case["H1"])
    assert text.endswith("}\n")
    assert "Bệnh viện" in text  # ensure_ascii=False: đọc được khi review diff
    assert text == dump_spec(golden_by_case["H1"])


def test_every_tamper_kind_has_an_expected_findings_row() -> None:
    assert set(EXPECTED_FINDINGS) == set(TamperKind)
    assert {kind for kind, codes in EXPECTED_FINDINGS.items() if codes} == WEEK5_DETECTABLE
    assert expected_findings_for([TamperKind.TOTAL_OVERWRITE]) == (
        FindingCode.TOTAL_MISMATCH,
        FindingCode.AMOUNT_WORDS_DIGITS_MISMATCH,
    )


def test_clean_spec_passes_check(golden_by_case: dict[str, InvoiceSpec]) -> None:
    assert check_spec(golden_by_case["H1"]) == []


def test_should_flag_inconsistent_numbers_when_no_tampering_is_labelled(
    golden_by_case: dict[str, InvoiceSpec],
) -> None:
    spec = golden_by_case["H1"]
    broken = replace(spec, invoice=replace(spec.invoice, subtotal=Decimal(1)))
    errors = check_spec(broken)
    assert "Tổng các dòng khác tiền hàng" in errors
    assert "Tiền hàng + thuế khác tổng" in errors


def test_should_flag_labels_that_disagree_with_the_findings_table(
    golden_by_case: dict[str, InvoiceSpec],
) -> None:
    spec = golden_by_case["H4"]
    wrong = replace(spec, labels=replace(spec.labels, expected_findings=()))
    assert "expected_findings không khớp bảng EXPECTED_FINDINGS" in check_spec(wrong)


def test_should_reject_non_synthetic_data_class(golden_by_case: dict[str, InvoiceSpec]) -> None:
    spec = replace(golden_by_case["H1"], data_class="REAL")
    assert "data_class phải là SYNTHETIC" in check_spec(spec)


def test_tampered_spec_skips_consistency_checks(golden_by_case: dict[str, InvoiceSpec]) -> None:
    # H4: tổng in đã bị sửa, nên số không khớp là chủ ý chứ không phải lỗi đặc tả.
    assert check_spec(golden_by_case["H4"]) == []
