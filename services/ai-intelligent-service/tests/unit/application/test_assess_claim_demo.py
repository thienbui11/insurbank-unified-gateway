"""Kết quả mà runbook demo (`docs/demo/README.md`) hứa cho hai hóa đơn E2 và cho H1 nộp lại.

LLM là bản giả trả đáp án, như test golden.
"""

from dataclasses import replace
from decimal import Decimal

import pytest

from evals.datagen import golden
from insurbank_ai.application.claim.assess_claim import AssessClaim, AssessClaimCommand
from insurbank_ai.domain.claim.decision import ClaimAssessment
from insurbank_ai.domain.invoice.validation import validate
from tests.support.assessment import CATALOG, AnswerKeyAuditor, RulesOnlyRetriever, assessment_command
from tests.support.golden import CASES

E2 = next(case for case in CASES if case["case_id"] == "E2")
H1 = next(case for case in CASES if case["case_id"] == "H1")


def _e2_command(case_id: str, used: int) -> AssessClaimCommand:
    invoice = next(s.invoice for s in golden.build_demo_specs() if s.labels.case_id == case_id)
    return replace(
        assessment_command(E2), invoice=invoice, ocr_findings=validate(invoice), inpatient_used=Decimal(used)
    )


async def _assess(case: dict[str, object], command: AssessClaimCommand) -> ClaimAssessment:
    result = await AssessClaim(RulesOnlyRetriever(), AnswerKeyAuditor(case), CATALOG).execute(command)
    return result.assessment


@pytest.mark.parametrize("case_id", ["E2", "E2B"])
async def test_first_e2_claim_takes_the_whole_remaining_limit(case_id: str) -> None:
    got = await _assess(E2, _e2_command(case_id, used=92_000_000))

    assert (got.decision.value, got.approved_amount) == ("PARTIAL", Decimal(8_000_000))
    assert got.fraud is not None
    assert got.fraud.score == 0


@pytest.mark.parametrize("case_id", ["E2", "E2B"])
async def test_second_e2_claim_is_rejected_once_the_limit_is_used_up(case_id: str) -> None:
    got = await _assess(E2, _e2_command(case_id, used=100_000_000))

    assert (got.decision.value, got.approved_amount) == ("REJECT", Decimal(0))
    assert "ANNUAL_LIMIT" in [reason.code for reason in got.reasons]


async def test_h1_submitted_again_goes_to_a_reviewer_as_a_duplicate() -> None:
    got = await _assess(H1, replace(assessment_command(H1), duplicate_of_claim_id="CLM-2026-0000000AA55"))

    assert got.decision.value == "MANUAL_REVIEW"
    assert got.fraud is not None
    assert [(signal.code.value, signal.weight) for signal in got.fraud.signals] == [("DUP_INVOICE", 50)]
    assert "SK-6.2" in got.cited_clauses
