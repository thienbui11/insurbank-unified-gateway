"""Kiểm tra tính nhất quán của bộ golden cases (không gọi LLM)."""

import json
from pathlib import Path

import pytest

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


@pytest.mark.parametrize("name", ["H1.json", "H4.json"])
def test_invoice_line_items_are_consistent(name: str) -> None:
    invoice = json.loads((MOCK_DATA / "claims" / "invoices" / name).read_text(encoding="utf-8"))
    for item in invoice["line_items"]:
        assert item["quantity"] * item["unit_price"] == item["amount"]
    line_sum = sum(item["amount"] for item in invoice["line_items"])
    if name == "H1.json":
        assert line_sum == invoice["total_amount"]
    else:  # H4: tổng in đã bị sửa, code phải phát hiện được
        assert line_sum == 12_250_000
        assert invoice["total_amount"] == 42_250_000
