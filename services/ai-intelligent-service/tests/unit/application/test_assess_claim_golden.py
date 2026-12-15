"""Test chấp nhận thẩm định trên 12 ca golden (thiết kế tuần 8, mục 9).

LLM ở đây là bản giả trả **ĐÁP ÁN**:
- H2 dòng 4 "Thực phẩm chức năng" thuộc loại trừ SK-5.1;
- M3 dòng 0 "Đèn pha" và dòng 1 "Cản trước" (phiếu viết tay) là `AUTO-HEAD-VIOS`, `AUTO-BUMP-VIOS`;
- điểm tường thuật lấy từ `LLM_NARRATIVE` của golden (H4, H5, M2 = 5).

Vì vậy test này chứng minh phần CODE (tính tiền, cổng quyết định, trích dẫn), không chứng minh chất lượng
LLM; chất lượng LLM đo bằng eval có marker `evals` (tuần 8b).

Tra cứu trả rỗng: ngữ cảnh chỉ có danh sách điều khoản loại trừ, đủ để thấy danh sách đóng luôn hiện đủ.
Điều khoản golden là các điều khoản chính, code có thể trích thêm (VD H5 thêm SK-4.1 vì có tiền giường),
nên kỳ vọng là golden ⊆ trích dẫn; số điều khoản thừa in ra để theo dõi.
"""

from typing import Any

import pytest

from insurbank_ai.application.claim.assess_claim import AssessClaim, AuditStatus
from insurbank_ai.application.ports.claim_audit import AuditContext, AuditResponse
from insurbank_ai.domain.claim.proposal import AuditProposal, LineProposal
from tests.support.assessment import CATALOG, RulesOnlyRetriever, assessment_command, money
from tests.support.golden import CASES, llm_points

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


def test_twelve_cases() -> None:
    assert len(CASES) == 12


@pytest.mark.parametrize("case", CASES, ids=lambda c: c["case_id"])
async def test_assessment_matches_golden(case: dict[str, Any]) -> None:
    expected = case["expected"]
    auditor = AnswerKeyAuditor(case)

    result = await AssessClaim(RulesOnlyRetriever(), auditor, CATALOG).execute(assessment_command(case))

    got = result.assessment
    assert got.decision.value == expected["decision"]
    assert got.claimed_amount == money(expected["claimed_amount"])
    assert got.approved_amount == money(expected["approved_amount"])
    assert (got.fraud.score if got.fraud else None) == expected["fraud_score"]
    assert (got.customer_action.value if got.customer_action else None) == expected.get("customer_action")
    assert set(expected["cited_clauses"]) <= set(got.cited_clauses), got.cited_clauses
    expected_status = AuditStatus.SKIPPED if case["case_id"] == "E1" else AuditStatus.ACCEPTED
    assert result.audit.status is expected_status


@pytest.mark.parametrize("case", CASES, ids=lambda c: c["case_id"])
async def test_llm_context_always_shows_the_full_exclusion_list(case: dict[str, Any]) -> None:
    auditor = AnswerKeyAuditor(case)

    await AssessClaim(RulesOnlyRetriever(), auditor, CATALOG).execute(assessment_command(case))

    for context in auditor.contexts:
        shown = {c.clause_id for c in context.clauses}
        assert set(context.exclusion_clause_ids) <= shown


@pytest.mark.parametrize("case", CASES, ids=lambda c: c["case_id"])
async def test_customer_message_never_says_fraud(case: dict[str, Any]) -> None:
    result = await AssessClaim(RulesOnlyRetriever(), AnswerKeyAuditor(case), CATALOG).execute(
        assessment_command(case)
    )

    assert "gian lận" not in result.assessment.customer_message.lower()
