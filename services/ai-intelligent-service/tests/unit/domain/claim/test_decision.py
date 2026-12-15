"""Cổng quyết định, điều khoản trích dẫn, giữ số tiền và thư gửi khách (thiết kế tuần 8, mục 6)."""

from dataclasses import replace
from datetime import date
from decimal import Decimal

import pytest

from insurbank_ai.domain.claim.coverage import Coverage, compute_coverage
from insurbank_ai.domain.claim.decision import (
    ClaimAssessment,
    CustomerAction,
    Decision,
    GateCode,
    InvariantViolationError,
    Reason,
    decide,
    ocr_gate,
    whole_claim_exclusion,
)
from insurbank_ai.domain.fraud import FraudResult, FraudSignal, SignalCode, route
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType, LineItem, VatRate
from insurbank_ai.domain.policy.benefits import Schedule, schedule_for

SK = schedule_for("SK-2026.1")
XE = schedule_for("XE-2026.1")
DAY = date(2026, 11, 3)


def _line(amount: int, code: str | None = None, qty: int = 1) -> LineItem:
    return LineItem(
        description="dòng",
        item_code=code,
        quantity=Decimal(qty),
        unit_price=Decimal(amount) / qty,
        amount=Decimal(amount),
        vat_rate=VatRate.KCT,
    )


def _invoice(*lines: LineItem, end: date = DAY, total: int | None = None) -> InvoiceExtraction:
    amount = sum((li.amount or Decimal(0) for li in lines), Decimal(0))
    return InvoiceExtraction(
        invoice_type=InvoiceType.HOSPITAL,
        service_start=DAY,
        service_end=end,
        line_items=lines,
        total_amount=Decimal(total) if total is not None else amount,
    )


def _fraud(*signals: tuple[SignalCode, int]) -> FraudResult:
    built = tuple(FraudSignal(code, weight, f"bằng chứng {code}") for code, weight in signals)
    score = min(100, sum(w for _, w in signals))
    return FraudResult(score, built, route(score))


OUTPATIENT = _invoice(_line(1_200_000, "MED-EXAM-OUT"))
CLEAN = _fraud()


def _decide(
    invoice: InvoiceExtraction = OUTPATIENT,
    *,
    fraud: FraudResult | None = CLEAN,
    coverage: Coverage | None = None,
    ocr_problem: str | None = None,
    audit_problem: str | None = None,
    exclusion: Reason | None = None,
    schedule: Schedule = SK,
) -> ClaimAssessment:
    if coverage is None and ocr_problem is None and audit_problem is None:
        coverage = compute_coverage(invoice, schedule)
    return decide(
        schedule,
        invoice.total_amount,
        ocr_problem=ocr_problem,
        fraud=fraud,
        exclusion=exclusion,
        audit_problem=audit_problem,
        coverage=coverage,
    )


# Cổng OCR


@pytest.mark.parametrize(
    ("invoice", "confidence", "problem"),
    [
        (InvoiceExtraction(invoice_type=InvoiceType.HOSPITAL, line_items=(_line(1),)), None, "tổng tiền"),
        (OUTPATIENT, 0.62, "0,62"),
        (_invoice(total=1_000), None, "dòng chi phí"),
        (_invoice(LineItem(description="mờ")), None, "dòng 1"),
    ],
)
def test_ocr_gate_stops_unreadable_money(
    invoice: InvoiceExtraction, confidence: float | None, problem: str
) -> None:
    found = ocr_gate(invoice, confidence)

    assert found is not None and problem in found


@pytest.mark.parametrize("confidence", [None, 0.9, 0.99])
def test_ocr_gate_lets_readable_invoices_through(confidence: float | None) -> None:
    assert ocr_gate(OUTPATIENT, confidence) is None


def test_unreadable_invoice_asks_for_a_new_photo_and_decides_nothing() -> None:
    result = _decide(fraud=None, ocr_problem="Độ tin cậy tổng tiền 0,62 dưới 0,90")

    assert result.decision is Decision.MANUAL_REVIEW
    assert result.customer_action is CustomerAction.REQUEST_RESUBMIT_IMAGE
    assert (result.claimed_amount, result.covered_amount, result.approved_amount, result.fraud) == (
        None,
        None,
        None,
        None,
    )
    assert result.cited_clauses == ("SK-6.1",)
    assert "chụp lại" in result.customer_message


# SIU


def test_siu_referral_pays_nothing_and_cites_only_signal_clauses() -> None:
    fraud = _fraud((SignalCode.DUP_INVOICE, 50), (SignalCode.IMAGE_NEAR_DUP, 20))

    result = _decide(fraud=fraud)

    assert result.decision is Decision.SIU_REFERRAL
    assert result.approved_amount == 0
    assert result.claimed_amount == Decimal(1_200_000)
    assert result.cited_clauses == ("SK-6.2",)
    assert GateCode.FRAUD_SIU_REFERRAL in [r.code for r in result.reasons]


def test_siu_referral_wins_even_when_the_llm_failed() -> None:
    fraud = _fraud(
        (SignalCode.SUM_MISMATCH, 30), (SignalCode.EINVOICE_MISMATCH, 25), (SignalCode.PRICE_INFLATION, 15)
    )

    result = _decide(fraud=fraud, audit_problem="hết thời gian")

    assert result.decision is Decision.SIU_REFERRAL
    assert result.cited_clauses == ("SK-6.1", "SK-6.3")


# Loại trừ toàn hồ sơ


@pytest.mark.parametrize(
    ("alcohol", "licence", "clause"),
    [
        (0.3, None, "XE-5.1"),
        (0.01, True, "XE-5.1"),
        (None, False, "XE-5.2"),
        (0.0, True, None),
        (None, None, None),
    ],
)
def test_whole_claim_exclusions_for_motor(
    alcohol: float | None, licence: bool | None, clause: str | None
) -> None:
    reason = whole_claim_exclusion(XE, alcohol_mg_per_l=alcohol, driver_licence_valid=licence)

    assert (reason.clause_id if reason else None) == clause


def test_health_has_no_whole_claim_exclusion_inputs() -> None:
    assert whole_claim_exclusion(SK, alcohol_mg_per_l=0.5, driver_licence_valid=False) is None


def test_excluded_claim_is_rejected_with_zero_and_a_low_score_like_m4() -> None:
    garage = InvoiceExtraction(
        invoice_type=InvoiceType.GARAGE, line_items=(_line(12_600_000),), total_amount=Decimal(12_600_000)
    )
    exclusion = whole_claim_exclusion(XE, alcohol_mg_per_l=0.3, driver_licence_valid=None)

    result = _decide(garage, exclusion=exclusion, schedule=XE)

    assert result.decision is Decision.REJECT
    assert result.approved_amount == 0
    assert result.fraud is not None and result.fraud.score == 0
    assert result.cited_clauses == ("XE-5.1",)


# LLM không dùng được


def test_unusable_llm_proposal_sends_the_claim_to_a_person_without_an_amount() -> None:
    result = _decide(audit_problem="Đề xuất LLM bị loại: dòng 3 không tồn tại")

    assert result.decision is Decision.MANUAL_REVIEW
    assert result.approved_amount is None and result.covered_amount is None
    assert result.claimed_amount == Decimal(1_200_000)
    assert GateCode.AUDIT_UNAVAILABLE in [r.code for r in result.reasons]


# Người duyệt (30-59)


def test_review_with_an_eligibility_signal_holds_the_amount_like_h5() -> None:
    invoice = _invoice(
        _line(48_000_000, "MED-DISC-SURG"), _line(3_000_000, "MED-ROOM-STD", qty=2), end=date(2026, 11, 5)
    )
    fraud = _fraud(
        (SignalCode.EARLY_CLAIM, 15), (SignalCode.NEAR_LIMIT, 10), (SignalCode.BEHAVIOR_ANOMALY, 20)
    )

    result = _decide(invoice, fraud=fraud)

    assert result.decision is Decision.MANUAL_REVIEW
    assert result.approved_amount is None
    assert result.covered_amount == Decimal(51_000_000)
    assert GateCode.AMOUNT_HELD in [r.code for r in result.reasons]
    assert {"SK-3.1", "SK-4.2"} <= set(result.cited_clauses)


def test_review_without_an_eligibility_signal_still_proposes_the_amount_like_e3() -> None:
    result = _decide(fraud=_fraud((SignalCode.PROMPT_INJECTION, 30)))

    assert result.decision is Decision.MANUAL_REVIEW
    assert result.approved_amount == Decimal(960_000)
    assert result.cited_clauses == ("SK-4.3",)


# Tự động (< 30)


def test_cost_sharing_alone_is_still_an_approval() -> None:
    result = _decide()

    assert result.decision is Decision.APPROVE
    assert (result.claimed_amount, result.covered_amount, result.approved_amount) == (
        Decimal(1_200_000),
        Decimal(1_200_000),
        Decimal(960_000),
    )


def test_uncovered_costs_make_a_partial_approval() -> None:
    invoice = _invoice(_line(1_100_000, "MED-EXAM-OUT"), _line(850_000))
    coverage = compute_coverage(invoice, SK, exclusions={1: "SK-5.1"})

    result = _decide(invoice, coverage=coverage)

    assert result.decision is Decision.PARTIAL
    assert result.approved_amount == Decimal(880_000)
    assert result.cited_clauses == ("SK-4.3", "SK-5.1")


def test_nothing_covered_is_a_rejection() -> None:
    invoice = _invoice(_line(850_000))
    coverage = compute_coverage(invoice, SK, exclusions={0: "SK-5.1"})

    result = _decide(invoice, coverage=coverage)

    assert result.decision is Decision.REJECT
    assert result.approved_amount == 0


def test_near_limit_cites_the_clause_of_the_cap_it_is_close_to() -> None:
    invoice = _invoice(_line(46_000_000, "MED-APPX-LAP"), end=date(2026, 11, 5))

    result = _decide(invoice, fraud=_fraud((SignalCode.NEAR_LIMIT, 10)))

    assert "SK-4.2" in result.cited_clauses


# Bất biến và thư


def test_money_invariants_are_checked_last() -> None:
    good = compute_coverage(OUTPATIENT, SK)
    broken = replace(good, approved=good.claimed + 1)

    with pytest.raises(InvariantViolationError, match="approved"):
        _decide(coverage=broken)


@pytest.mark.parametrize(
    "fraud",
    [
        CLEAN,
        _fraud((SignalCode.PROMPT_INJECTION, 30)),
        _fraud((SignalCode.DUP_INVOICE, 50), (SignalCode.SUM_MISMATCH, 30)),
    ],
)
def test_customer_message_never_says_fraud(fraud: FraudResult) -> None:
    result = _decide(fraud=fraud)

    assert "gian lận" not in result.customer_message.lower()
    assert result.customer_message


def test_approval_message_states_the_amount_and_clauses() -> None:
    result = _decide()

    assert "960.000" in result.customer_message
    assert "SK-4.3" in result.customer_message
