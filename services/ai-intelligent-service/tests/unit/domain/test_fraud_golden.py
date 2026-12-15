"""Test chấp nhận Fraud Score trên 11 ca golden có `fraud_score` là số (E1 dừng ở cổng OCR, tuần 8).

Điểm `LLM_NARRATIVE` ở đây LẤY TỪ ĐÁP ÁN golden (không gọi LLM), nên test này chứng minh phần
QUY TẮC của bộ tính điểm, không chứng minh chất lượng LLM.

`FraudEvidence` dựng từ đặc tả hóa đơn (`invoice`), `validate()` của tuần 5, `inputs` của ca và bảng
dữ kiện `FACTS` dưới đây. Nguồn từng dữ kiện:

- Ngày hiệu lực: `mock-data/seed/policy_seed.sql` (M2 lấy `policy_issued_at` 22:40 UTC+7 trong `inputs`).
- Biển số hợp đồng: M1 và M3 lấy từ `inputs`; seed không có biển số nên M2 và M4 dùng chính biển số
  trên chứng từ (giả định khớp, để chứng minh không báo nhầm).
- Trạng thái tra cứu HĐĐT: H4 `MISMATCH` (tổng in bị sửa), M3 `NOT_ELIGIBLE` (phiếu viết tay), còn lại
  `VERIFIED` (H3 là hóa đơn thật đã được trả ở claim cũ).
- Garage liên kết và giám định: M1, M2, M4 liên kết; M3 ngoài danh sách, không giám định
  (`claim-mock-data.md`, `sellers.json` không có Garage Hòa Bình).
- Đặc trưng hành vi H5 tính tay từ `transactions/H5_transactions_3m.json`: tài khoản mở 15/09, tính đến
  `demo_today` 15/11 là 61 ngày; `salary_credits_3m` = 0; hai khoản CREDIT từ cá nhân ngày 18/09 vào
  trước lệnh trừ phí AUTO_DEBIT ngày 20/09 (2 ngày, trong 7 ngày).
- NEAR_LIMIT của H5: phẫu thuật 48.000.000 trên trần 50.000.000 (96%, SK-4.2, theo `golden_cases.json`).
- M3 dòng 0 ("Đèn pha"): mã phân loại `AUTO-HEAD-VIOS` do bước phân loại tuần 8 sẽ đưa vào.
"""

import json
from dataclasses import dataclass, field
from datetime import date, datetime
from decimal import Decimal
from pathlib import Path
from typing import Any

import pytest

from evals.datagen.spec import load_spec
from insurbank_ai.domain.fraud import (
    BehaviorFeatures,
    BenefitUsage,
    FraudEvidence,
    LineOfBusiness,
    Routing,
    assess_fraud,
    effective_at_from_date,
)
from insurbank_ai.domain.invoice.validation import validate
from insurbank_ai.domain.invoice.verification import VerificationStatus

MOCK_DATA = Path(__file__).resolve().parents[5] / "mock-data"
GOLDEN = json.loads((MOCK_DATA / "claims" / "golden_cases.json").read_text(encoding="utf-8"))
SCORED = [c for c in GOLDEN["cases"] if c["expected"]["fraud_score"] is not None]
THRESHOLDS = GOLDEN["fraud_thresholds"]


def _price_reference() -> dict[str, Decimal]:
    lines = (MOCK_DATA / "price_reference.csv").read_text(encoding="utf-8").splitlines()[1:]
    rows = (line.split(",") for line in lines if line)
    return {row[0]: Decimal(row[2]) for row in rows}


@dataclass(frozen=True)
class Facts:
    effective: date | None
    verification: VerificationStatus
    policy_plate: str | None = None
    garage_is_partner: bool | None = None
    pre_repair_survey: bool | None = None
    behavior: BehaviorFeatures | None = None
    benefit_usage: tuple[BenefitUsage, ...] | None = None
    classified: dict[int, str] = field(default_factory=dict)


FACTS: dict[str, Facts] = {
    "H1": Facts(date(2026, 3, 1), VerificationStatus.VERIFIED),
    "H2": Facts(date(2026, 2, 10), VerificationStatus.VERIFIED),
    "H3": Facts(date(2026, 1, 20), VerificationStatus.VERIFIED),
    "H4": Facts(date(2026, 4, 1), VerificationStatus.MISMATCH),
    "H5": Facts(
        date(2026, 9, 20),
        VerificationStatus.VERIFIED,
        behavior=BehaviorFeatures(
            account_age_days=61, salary_credits_3m=0, third_party_credit_before_premium=True
        ),
        benefit_usage=(BenefitUsage("Phẫu thuật", Decimal(48_000_000), Decimal(50_000_000)),),
    ),
    "M1": Facts(
        date(2026, 2, 1), VerificationStatus.VERIFIED, policy_plate="51K-234.56", garage_is_partner=True
    ),
    "M2": Facts(None, VerificationStatus.VERIFIED, policy_plate="51H-468.21", garage_is_partner=True),
    "M3": Facts(
        date(2026, 3, 12),
        VerificationStatus.NOT_ELIGIBLE,
        policy_plate="51K-234.56",
        garage_is_partner=False,
        pre_repair_survey=False,
        classified={0: "AUTO-HEAD-VIOS"},
    ),
    "M4": Facts(
        date(2026, 7, 8), VerificationStatus.VERIFIED, policy_plate="30G-517.08", garage_is_partner=True
    ),
    "E2": Facts(date(2026, 1, 5), VerificationStatus.VERIFIED),
    "E3": Facts(date(2026, 6, 15), VerificationStatus.VERIFIED),
}


def _date(value: str | None) -> date | None:
    return date.fromisoformat(value) if value else None


def _build(case: dict[str, Any]) -> FraudEvidence:
    inputs = case["inputs"]
    facts = FACTS[case["case_id"]]
    spec = load_spec(MOCK_DATA / "claims" / inputs["invoice"])
    if "policy_issued_at" in inputs:
        effective_at = datetime.fromisoformat(inputs["policy_issued_at"])
    else:
        assert facts.effective is not None
        effective_at = effective_at_from_date(facts.effective)
    llm = sum(s["weight"] for s in case["expected"]["fraud_signals"] if s["code"] == "LLM_NARRATIVE")
    return FraudEvidence(
        line_of_business=LineOfBusiness(case["line_of_business"]),
        invoice=spec.invoice,
        ocr_findings=validate(spec.invoice),
        verification_status=facts.verification,
        duplicate_of_claim_id=inputs.get("previous_claim_id"),
        policy_plate=facts.policy_plate,
        plate_confidence=inputs.get("plate_confidence", 0.95 if facts.policy_plate else None),
        policy_effective_at=effective_at,
        declared_incident_date=_date(inputs.get("accident_reported")),
        photo_exif_date=_date(inputs.get("photo_exif_date")),
        image_phash_similarity=inputs.get("image_phash_similarity"),
        behavior=facts.behavior,
        benefit_usage=facts.benefit_usage,
        garage_is_partner=facts.garage_is_partner,
        pre_repair_survey=facts.pre_repair_survey,
        price_reference=_price_reference(),
        classified_item_codes=facts.classified,
        llm_points=llm or None,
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
