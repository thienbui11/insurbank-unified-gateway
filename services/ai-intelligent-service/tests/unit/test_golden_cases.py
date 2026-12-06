"""Kiểm tra tính nhất quán của bộ golden cases (không gọi LLM)."""

import json
from pathlib import Path

import pytest

from evals.datagen.spec import check_spec, load_spec
from insurbank_ai.domain.invoice.validation import validate

MOCK_DATA = Path(__file__).resolve().parents[4] / "mock-data"
GOLDEN = json.loads((MOCK_DATA / "claims" / "golden_cases.json").read_text(encoding="utf-8"))
CASES = GOLDEN["cases"]
THRESHOLDS = GOLDEN["fraud_thresholds"]


def test_has_twelve_unique_cases() -> None:
    ids = [c["case_id"] for c in CASES]
    assert len(ids) == 12
    assert len(set(ids)) == 12


@pytest.mark.parametrize("case", CASES, ids=lambda c: c["case_id"])
def test_fraud_score_equals_sum_of_signal_weights(case: dict) -> None:
    expected = case["expected"]
    if expected["fraud_score"] is None:
        pytest.skip("OCR chưa đủ tin cậy, không tính điểm")
    llm = sum(s["weight"] for s in expected["fraud_signals"] if s["code"] == "LLM_NARRATIVE")
    rules = sum(s["weight"] for s in expected["fraud_signals"] if s["code"] != "LLM_NARRATIVE")
    assert llm <= THRESHOLDS["llm_max_points"]
    assert expected["fraud_score"] == min(100, rules + llm)


@pytest.mark.parametrize("case", CASES, ids=lambda c: c["case_id"])
def test_high_score_never_pays(case: dict) -> None:
    expected = case["expected"]
    if expected["fraud_score"] is not None and expected["fraud_score"] >= THRESHOLDS["siu_referral_from"]:
        assert expected["decision"] == "SIU_REFERRAL"
        assert expected["approved_amount"] == 0


@pytest.mark.parametrize("case", CASES, ids=lambda c: c["case_id"])
def test_invoice_spec_is_consistent_and_matches_claim(case: dict) -> None:
    """Đặc tả schema 2 (`evals/datagen`): tự nhất quán, tổng in khớp số tiền yêu cầu bồi thường."""
    spec = load_spec(MOCK_DATA / "claims" / case["inputs"]["invoice"])
    assert spec.labels.case_id == case["case_id"]
    assert spec.data_class == "SYNTHETIC"
    assert check_spec(spec) == []
    claimed = case["expected"]["claimed_amount"]
    if claimed is None:  # E1: OCR không chắc, chưa có số yêu cầu; sự thật nền là ứng viên đầu tiên
        candidates = case["inputs"]["total_amount_candidates"]
        assert spec.invoice.total_amount == candidates[0]
    else:
        assert spec.invoice.total_amount == claimed


@pytest.mark.parametrize("case", CASES, ids=lambda c: c["case_id"])
def test_week5_validator_finds_exactly_the_labelled_tampering(case: dict) -> None:
    spec = load_spec(MOCK_DATA / "claims" / case["inputs"]["invoice"])
    codes = tuple(dict.fromkeys(finding.code for finding in validate(spec.invoice)))
    assert codes == spec.labels.expected_findings


def test_h4_printed_total_was_overwritten() -> None:
    spec = load_spec(MOCK_DATA / "claims" / "invoices" / "H4.json")
    line_sum = sum(item.amount or 0 for item in spec.invoice.line_items)
    assert line_sum == 12_250_000
    assert spec.invoice.total_amount == 42_250_000
    assert spec.labels.tampering[0].original == {"total_amount": "12250000"}
