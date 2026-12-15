"""Test chấp nhận Fraud Score trên 11 ca golden có `fraud_score` là số (E1 dừng ở cổng OCR, tuần 8).

Điểm `LLM_NARRATIVE` ở đây LẤY TỪ ĐÁP ÁN golden (không gọi LLM), nên test này chứng minh phần
QUY TẮC của bộ tính điểm, không chứng minh chất lượng LLM.

`FraudEvidence` dựng từ đặc tả hóa đơn (`invoice`), `validate()` của tuần 5, `inputs` của ca và bảng
dữ kiện `FACTS` trong `tests/support/golden.py` (nguồn từng dữ kiện ghi ở đó).
"""

from typing import Any

import pytest

from evals.datagen.spec import load_spec
from insurbank_ai.domain.fraud import (
    FraudEvidence,
    LineOfBusiness,
    Routing,
    assess_fraud,
)
from insurbank_ai.domain.invoice.validation import validate
from tests.support.golden import (
    CASES,
    FACTS,
    GOLDEN,
    MOCK_DATA,
    effective_at,
    llm_points,
    parse_date,
    plate_confidence,
    price_reference,
)

SCORED = [c for c in CASES if c["expected"]["fraud_score"] is not None]
THRESHOLDS = GOLDEN["fraud_thresholds"]


def _build(case: dict[str, Any]) -> FraudEvidence:
    inputs = case["inputs"]
    facts = FACTS[case["case_id"]]
    spec = load_spec(MOCK_DATA / "claims" / inputs["invoice"])
    return FraudEvidence(
        line_of_business=LineOfBusiness(case["line_of_business"]),
        invoice=spec.invoice,
        ocr_findings=validate(spec.invoice),
        verification_status=facts.verification,
        duplicate_of_claim_id=inputs.get("previous_claim_id"),
        policy_plate=facts.policy_plate,
        plate_confidence=plate_confidence(case),
        policy_effective_at=effective_at(case),
        declared_incident_date=parse_date(inputs.get("accident_reported")),
        photo_exif_date=parse_date(inputs.get("photo_exif_date")),
        image_phash_similarity=inputs.get("image_phash_similarity"),
        behavior=facts.behavior,
        benefit_usage=facts.benefit_usage,
        garage_is_partner=facts.garage_is_partner,
        pre_repair_survey=facts.pre_repair_survey,
        price_reference=price_reference(),
        classified_item_codes=facts.classified,
        llm_points=llm_points(case) or None,
    )


def test_eleven_scored_cases() -> None:
    assert len(SCORED) == 11
    assert {c["case_id"] for c in SCORED} == set(FACTS)


@pytest.mark.parametrize("case", SCORED, ids=lambda c: c["case_id"])
def test_fraud_score_matches_golden(case: dict[str, Any]) -> None:
    expected = case["expected"]
    result = assess_fraud(_build(case))
    got = sorted((s.code.value, s.weight) for s in result.signals)
    want = sorted((s["code"], s["weight"]) for s in expected["fraud_signals"])
    assert got == want
    assert result.score == expected["fraud_score"]
    for signal in result.signals:
        assert signal.evidence


@pytest.mark.parametrize("case", SCORED, ids=lambda c: c["case_id"])
def test_routing_follows_golden_thresholds(case: dict[str, Any]) -> None:
    score = case["expected"]["fraud_score"]
    result = assess_fraud(_build(case))
    if score >= THRESHOLDS["siu_referral_from"]:
        assert result.routing is Routing.SIU_REFERRAL
    elif score >= THRESHOLDS["manual_review_from"]:
        assert result.routing is Routing.MANUAL_REVIEW
    else:
        assert result.routing is Routing.AUTO


def test_evidence_never_leaks_buyer_identity() -> None:
    for case in SCORED:
        spec = load_spec(MOCK_DATA / "claims" / case["inputs"]["invoice"])
        text = " ".join(s.evidence for s in assess_fraud(_build(case)).signals)
        for secret in (spec.invoice.buyer_name, spec.invoice.buyer_citizen_id):
            if secret:
                assert secret not in text
