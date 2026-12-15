"""Schema HTTP của API thẩm định (Pydantic chỉ nằm ở biên). Hợp đồng: `contracts/openapi/ai-service.yaml`.

- Request: camelCase, **không nhận trường lạ** (Java gõ sai tên trường thì lỗi ngay, không lặng lẽ bỏ qua
  một dữ kiện như nồng độ cồn). Tiền là chuỗi `DecimalAmount`, không nhận number. Thời điểm phải có múi giờ.
- Response: camelCase, dựng từ bản ghi đã lưu (`claim_assessments.result`, snake_case) cùng cách `OcrJobOut`.
- `request_hash`: SHA-256 của request đã chuẩn hóa: tiền về dạng `decimal_string`, thời điểm về UTC, khóa
  sắp xếp. `"0"` và `"0.00"`, hay cùng thời điểm viết theo múi giờ khác, ra cùng hash.
"""

import hashlib
import json
from datetime import UTC, date, datetime
from decimal import Decimal
from typing import Annotated, Any, Final
from uuid import UUID

from pydantic import AwareDatetime, BaseModel, ConfigDict, Field, StringConstraints
from pydantic.alias_generators import to_camel

from insurbank_ai.application.claim.submit_assessment import ClaimFacts
from insurbank_ai.application.ocr.codec import decimal_string
from insurbank_ai.application.ports.claim_assessments import StoredAssessment
from insurbank_ai.domain.fraud import BehaviorFeatures

MONEY_PATTERN: Final = r"^\d{1,17}(\.\d{1,2})?$"

DecimalAmount = Annotated[str, StringConstraints(pattern=MONEY_PATTERN)]
ClaimId = Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9][A-Za-z0-9._:/-]{0,63}$")]
Ratio = Annotated[float, Field(ge=0, le=1)]


class _Request(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, extra="forbid", frozen=True)


class _CamelModel(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True)


class PolicyFactsIn(_Request):
    effective_at: AwareDatetime
    plate: Annotated[str, StringConstraints(min_length=1, max_length=20)] | None = None
    insured_vehicle: Annotated[str, StringConstraints(min_length=1, max_length=120)] | None = None
    inpatient_used: DecimalAmount | None = Field(
        default=None, description="Hạn mức nội trú đã dùng trong năm hợp đồng (Policy Service gửi)."
    )


class IncidentFactsIn(_Request):
    declared_date: date | None = None
    photo_exif_date: date | None = None
    alcohol_mg_per_l: Annotated[float, Field(ge=0, le=10)] | None = None
    driver_licence_valid: bool | None = None
    garage_is_partner: bool | None = None
    pre_repair_survey: bool | None = None


class BehaviorIn(_Request):
    account_age_days: Annotated[int, Field(ge=0)] | None = None
    salary_credits_3m: Annotated[int, Field(ge=0)] | None = Field(default=None, alias="salaryCredits3m")
    """Alias viết tay: `to_camel` sinh `salaryCredits3M`."""
    third_party_credit_before_premium: bool | None = None


class HistoryFactsIn(_Request):
    duplicate_of_claim_id: ClaimId | None = None
    image_phash_similarity: Ratio | None = None
    behavior: BehaviorIn | None = None


class AssessClaimRequest(_Request):
    claim_id: ClaimId
    product_version: Annotated[str, StringConstraints(min_length=1, max_length=40)]
    ocr_job_id: UUID
    policy: PolicyFactsIn
    incident: IncidentFactsIn = IncidentFactsIn()
    history: HistoryFactsIn = HistoryFactsIn()

    def facts(self) -> ClaimFacts:
        p, i, h = self.policy, self.incident, self.history
        b = h.behavior
        return ClaimFacts(
            policy_effective_at=p.effective_at,
            policy_plate=p.plate,
            insured_vehicle=p.insured_vehicle,
            inpatient_used=None if p.inpatient_used is None else Decimal(p.inpatient_used),
            declared_incident_date=i.declared_date,
            photo_exif_date=i.photo_exif_date,
            alcohol_mg_per_l=i.alcohol_mg_per_l,
            driver_licence_valid=i.driver_licence_valid,
            garage_is_partner=i.garage_is_partner,
            pre_repair_survey=i.pre_repair_survey,
            duplicate_of_claim_id=h.duplicate_of_claim_id,
            image_phash_similarity=h.image_phash_similarity,
            behavior=None
            if b is None
            else BehaviorFeatures(
                account_age_days=b.account_age_days,
                salary_credits_3m=b.salary_credits_3m,
                third_party_credit_before_premium=b.third_party_credit_before_premium,
            ),
        )

    def request_hash(self) -> str:
        data: dict[str, Any] = self.model_dump(mode="json")
        policy = data["policy"]
        policy["effective_at"] = self.policy.effective_at.astimezone(UTC).isoformat()
        if self.policy.inpatient_used is not None:
            policy["inpatient_used"] = decimal_string(Decimal(self.policy.inpatient_used))
        canonical = json.dumps(data, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
        return hashlib.sha256(canonical.encode()).hexdigest()


class FraudSignalOut(_CamelModel):
    code: str
    weight: int
    evidence: str


class FraudOut(_CamelModel):
    score: int
    routing: str
    signals: list[FraudSignalOut]


class ReasonOut(_CamelModel):
    code: str
    clause_id: str | None
    detail: str


class LineOut(_CamelModel):
    index: int
    description: str | None
    claimed_amount: str
    covered_amount: str
    item_code: str | None
    code_source: str | None
    category: str
    exclusion_clause_id: str | None


class AdjustmentOut(_CamelModel):
    code: str
    clause_id: str | None
    detail: str


class AuditOut(_CamelModel):
    status: str
    context_clauses: list[str]
    model: str | None
    prompt_version: str | None
    problem: str | None
    narrative_reason: str | None


class ClaimAssessmentOut(_CamelModel):
    assessment_id: UUID
    claim_id: str
    ocr_job_id: UUID
    product_version: str
    created_at: datetime
    decision: str
    claimed_amount: str | None
    covered_amount: str | None
    approved_amount: str | None = Field(
        description="Đề xuất của AI; Policy Service quyết định số chi cuối cùng (trừ hạn mức)."
    )
    currency: str
    claim_kind: str | None
    fraud: FraudOut | None
    reasons: list[ReasonOut]
    cited_clauses: list[str]
    lines: list[LineOut]
    adjustments: list[AdjustmentOut]
    customer_action: str | None
    customer_message: str
    audit: AuditOut

    @classmethod
    def from_stored(cls, stored: StoredAssessment) -> "ClaimAssessmentOut":
        return cls.model_validate(
            {
                **stored.result,
                "assessment_id": stored.id,
                "ocr_job_id": stored.ocr_job_id,
                "created_at": stored.created_at,
            }
        )
