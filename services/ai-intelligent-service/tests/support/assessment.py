"""Dựng đầu vào `AssessClaim` cho 12 ca golden, dùng chung cho test đáp án (unit) và eval LLM thật.

Tra cứu chỉ trả điều khoản được hỏi đích danh (`RulesOnlyRetriever`): ngữ cảnh LLM chỉ có danh sách
điều khoản loại trừ, để chất lượng phân loại đo được tách khỏi chất lượng tra cứu (đo riêng, tuần 7).
"""

from collections.abc import Sequence
from decimal import Decimal
from typing import Any

from evals.datagen.spec import load_spec
from insurbank_ai.application.claim.assess_claim import AssessClaimCommand
from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.claim_audit import AuditContext, AuditResponse
from insurbank_ai.application.ports.clauses import RetrievedClause
from insurbank_ai.domain.claim.catalog import parse_price_catalog
from insurbank_ai.domain.claim.proposal import AuditProposal, LineProposal
from insurbank_ai.domain.invoice.validation import validate
from insurbank_ai.domain.policy.benefits import HealthSchedule, schedule_for
from insurbank_ai.domain.policy.clause import Clause, parse_clauses
from tests.support.golden import FACTS, MOCK_DATA, effective_at, llm_points, parse_date, plate_confidence

CATALOG = parse_price_catalog((MOCK_DATA / "price_reference.csv").read_text(encoding="utf-8"))
RULES = {
    c.clause_id: c
    for path in sorted((MOCK_DATA / "policy-rules").glob("*.md"))
    for c in parse_clauses(path.read_text(encoding="utf-8"))
}


class RulesOnlyRetriever:
    async def retrieve(self, product_version: str, query: str, limit: int = 5) -> list[RetrievedClause]:
        return []

    async def fetch(self, product_version: str, clause_ids: Sequence[str]) -> list[Clause]:
        return [RULES[c] for c in clause_ids if RULES[c].product_version == product_version]


def assessment_command(case: dict[str, Any]) -> AssessClaimCommand:
    inputs = case["inputs"]
    facts = FACTS.get(case["case_id"])
    invoice = load_spec(MOCK_DATA / "claims" / inputs["invoice"]).invoice
    used = inputs.get("used_limit")
    if used is not None:
        schedule = schedule_for(case["product_version"])
        assert isinstance(schedule, HealthSchedule)
        assert Decimal(inputs["annual_limit"]) == schedule.inpatient_annual_limit
    return AssessClaimCommand(
        claim_id=case["claim_id"],
        product_version=case["product_version"],
        invoice=invoice,
        ocr_findings=validate(invoice),
        verification_status=facts.verification if facts else None,
        total_amount_confidence=inputs.get("total_amount_confidence"),
        data_class=DataClass.SYNTHETIC,
        policy_effective_at=effective_at(case),
        policy_plate=facts.policy_plate if facts else None,
        plate_confidence=plate_confidence(case),
        inpatient_used=Decimal(used) if used is not None else None,
        declared_incident_date=parse_date(inputs.get("accident_reported")),
        photo_exif_date=parse_date(inputs.get("photo_exif_date")),
        alcohol_mg_per_l=inputs.get("police_report_alcohol_mg_per_l"),
        garage_is_partner=facts.garage_is_partner if facts else None,
        pre_repair_survey=facts.pre_repair_survey if facts else None,
        duplicate_of_claim_id=inputs.get("previous_claim_id"),
        image_phash_similarity=inputs.get("image_phash_similarity"),
        behavior=facts.behavior if facts else None,
        insured_vehicle=facts.vehicle if facts else None,
    )


def money(value: int | None) -> Decimal | None:
    return Decimal(value) if value is not None else None


ANSWER_KEY: dict[str, tuple[dict[int, str], dict[int, str]]] = {
    "H2": ({4: "SK-5.1"}, {}),
    "M3": ({}, {0: "AUTO-HEAD-VIOS", 1: "AUTO-BUMP-VIOS"}),
}
"""Ca → (dòng → điều khoản loại trừ, dòng → mã danh mục). Ca không có ở đây: mọi dòng để trống."""


class AnswerKeyAuditor:
    def __init__(self, case: dict[str, Any]) -> None:
        self._exclusions, self._codes = ANSWER_KEY.get(case["case_id"], ({}, {}))
        self._points = llm_points(case)
        self.contexts: list[AuditContext] = []

    async def propose(self, context: AuditContext) -> AuditResponse:
        self.contexts.append(context)
        lines = tuple(
            LineProposal(
                line.index,
                item_code=self._codes.get(line.index),
                exclusion_clause_id=self._exclusions.get(line.index),
            )
            for line in context.lines
        )
        return AuditResponse(
            AuditProposal(lines, self._points, ""), model="answer-key", prompt_version="golden"
        )
