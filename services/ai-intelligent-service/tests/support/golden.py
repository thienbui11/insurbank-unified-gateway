"""Dữ kiện các ca golden dùng chung cho test Fraud Score (tuần 7) và test thẩm định (tuần 8).

Nguồn từng dữ kiện:

- Ngày hiệu lực: `mock-data/seed/policy_seed.sql` (M2 lấy `policy_issued_at` 22:40 UTC+7 trong `inputs`).
- Biển số hợp đồng: M1 và M3 lấy từ `inputs`; seed không có biển số nên M2 và M4 dùng chính biển số
  trên chứng từ (giả định khớp, để chứng minh không báo nhầm).
- Trạng thái tra cứu HĐĐT: H4 `MISMATCH` (tổng in bị sửa), M3 `NOT_ELIGIBLE` (phiếu viết tay), còn lại
  `VERIFIED` (H3 là hóa đơn thật đã được trả ở claim cũ).
- Dòng xe: seed không có, nên M1-M4 dùng `Toyota Vios 2022`, dòng xe của mọi mã phụ tùng trong
  `price_reference.csv` và của mô tả in trên phiếu M1, M2, M4 ("Đèn pha trái Toyota Vios").
- Garage liên kết và giám định: M1, M2, M4 liên kết; M3 ngoài danh sách, không giám định
  (`claim-mock-data.md`, `sellers.json` không có Garage Hòa Bình).
- Đặc trưng hành vi H5 tính tay từ `transactions/H5_transactions_3m.json`: tài khoản mở 15/09, tính đến
  `demo_today` 15/11 là 61 ngày; `salary_credits_3m` = 0; hai khoản CREDIT từ cá nhân ngày 18/09 vào
  trước lệnh trừ phí AUTO_DEBIT ngày 20/09 (2 ngày, trong 7 ngày).
- NEAR_LIMIT của H5 (chỉ test Fraud Score dùng; test thẩm định để code tự tính từ dòng phẫu thuật):
  phẫu thuật 48.000.000 trên trần 50.000.000 (96%, SK-4.2).
- M3 dòng 0 ("Đèn pha") và dòng 1 ("Cản trước"): mã phân loại `AUTO-HEAD-VIOS`, `AUTO-BUMP-VIOS` (test
  thẩm định lấy từ LLM giả trả đáp án). Cản trước thêm từ 15/12/2026: cùng phiếu đã suy ra dòng Vios cho
  đèn pha, và 9.500.000 gấp 2,26 lần tham chiếu 4.200.000. Dòng 2 "Sơn" tính trọn gói nên không gán mã
  "Sơn 1 tấm" (khác đơn vị, không so giá được).
"""

import json
from dataclasses import dataclass, field
from datetime import date, datetime
from decimal import Decimal
from pathlib import Path
from typing import Any

from insurbank_ai.domain.fraud import BehaviorFeatures, BenefitUsage, effective_at_from_date
from insurbank_ai.domain.invoice.verification import VerificationStatus

MOCK_DATA = Path(__file__).resolve().parents[4] / "mock-data"
GOLDEN: dict[str, Any] = json.loads((MOCK_DATA / "claims" / "golden_cases.json").read_text(encoding="utf-8"))
CASES: list[dict[str, Any]] = GOLDEN["cases"]


def price_reference() -> dict[str, Decimal]:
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
    vehicle: str | None = None


VIOS = "Toyota Vios 2022"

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
        date(2026, 2, 1),
        VerificationStatus.VERIFIED,
        policy_plate="51K-234.56",
        garage_is_partner=True,
        vehicle=VIOS,
    ),
    "M2": Facts(
        None, VerificationStatus.VERIFIED, policy_plate="51H-468.21", garage_is_partner=True, vehicle=VIOS
    ),
    "M3": Facts(
        date(2026, 3, 12),
        VerificationStatus.NOT_ELIGIBLE,
        policy_plate="51K-234.56",
        garage_is_partner=False,
        pre_repair_survey=False,
        classified={0: "AUTO-HEAD-VIOS", 1: "AUTO-BUMP-VIOS"},
        vehicle=VIOS,
    ),
    "M4": Facts(
        date(2026, 7, 8),
        VerificationStatus.VERIFIED,
        policy_plate="30G-517.08",
        garage_is_partner=True,
        vehicle=VIOS,
    ),
    "E2": Facts(date(2026, 1, 5), VerificationStatus.VERIFIED),
    "E3": Facts(date(2026, 6, 15), VerificationStatus.VERIFIED),
}
"""Dữ kiện của 11 ca có điểm. E1 dừng ở cổng OCR nên không cần."""


def parse_date(value: str | None) -> date | None:
    return date.fromisoformat(value) if value else None


def effective_at(case: dict[str, Any]) -> datetime | None:
    inputs = case["inputs"]
    if "policy_issued_at" in inputs:
        return datetime.fromisoformat(inputs["policy_issued_at"])
    facts = FACTS.get(case["case_id"])
    if facts is None or facts.effective is None:
        return None
    return effective_at_from_date(facts.effective)


def llm_points(case: dict[str, Any]) -> int:
    """Điểm `LLM_NARRATIVE` của ĐÁP ÁN golden (không gọi LLM)."""
    return sum(s["weight"] for s in case["expected"]["fraud_signals"] if s["code"] == "LLM_NARRATIVE")


def plate_confidence(case: dict[str, Any]) -> float | None:
    facts = FACTS.get(case["case_id"])
    default = 0.95 if facts is not None and facts.policy_plate else None
    value: float | None = case["inputs"].get("plate_confidence", default)
    return value
