"""Bản ghi JSON của một kết quả thẩm định: thứ được lưu vào `claim_assessments.result` và trả qua API."""

import json
from dataclasses import replace
from typing import Any

from insurbank_ai.application.claim.assess_claim import AssessClaim, AssessClaimResult
from insurbank_ai.application.claim.record import assessment_record
from tests.support.assessment import CATALOG, AnswerKeyAuditor, RulesOnlyRetriever, assessment_command
from tests.support.golden import CASES


async def _assess(case_id: str) -> AssessClaimResult:
    case = next(c for c in CASES if c["case_id"] == case_id)
    use_case = AssessClaim(RulesOnlyRetriever(), AnswerKeyAuditor(case), CATALOG)
    return await use_case.execute(assessment_command(case))


async def test_partial_claim_record_carries_amounts_as_decimal_strings() -> None:
    record: dict[str, Any] = assessment_record(await _assess("H2"))

    assert record["decision"] == "PARTIAL"
    assert (record["claimed_amount"], record["approved_amount"]) == ("1950000", "880000")
    assert record["currency"] == "VND"
    assert record["claim_kind"] == "OUTPATIENT"
    excluded = record["lines"][4]
    assert excluded["exclusion_clause_id"] == "SK-5.1"
    assert (excluded["claimed_amount"], excluded["covered_amount"]) == ("850000", "0")
    assert "SK-5.1" in record["cited_clauses"]
    assert any(a["code"] == "COPAY" for a in record["adjustments"])


async def test_record_keeps_the_audit_trail() -> None:
    record: dict[str, Any] = assessment_record(await _assess("H2"))

    audit = record["audit"]
    assert (audit["status"], audit["model"], audit["prompt_version"]) == ("ACCEPTED", "answer-key", "golden")
    assert "SK-5.1" in audit["context_clauses"]
    assert audit["problem"] is None


async def test_fraud_signals_are_recorded_with_routing() -> None:
    record: dict[str, Any] = assessment_record(await _assess("M3"))

    fraud = record["fraud"]
    assert (fraud["score"], fraud["routing"]) == (95, "SIU_REFERRAL")
    assert {s["code"] for s in fraud["signals"]} >= {"PRICE_INFLATION"}
    assert all(isinstance(s["weight"], int) and s["evidence"] for s in fraud["signals"])


async def test_unreadable_invoice_has_no_amounts_and_asks_for_a_new_image() -> None:
    record: dict[str, Any] = assessment_record(await _assess("E1"))

    assert record["decision"] == "MANUAL_REVIEW"
    assert (record["claimed_amount"], record["covered_amount"], record["approved_amount"]) == (
        None,
        None,
        None,
    )
    assert (record["fraud"], record["claim_kind"], record["lines"]) == (None, None, [])
    assert record["customer_action"] == "REQUEST_RESUBMIT_IMAGE"
    assert record["audit"]["status"] == "SKIPPED"


async def test_record_never_keeps_the_buyer_identity_number() -> None:
    """Báo cáo được giữ lâu dài ở ai_db và policy_db, và hiện cho người duyệt: không chứa số giấy tờ."""
    case = next(c for c in CASES if c["case_id"] == "H2")
    command = assessment_command(case)
    lines = tuple(
        replace(line, description=f"{line.description} BN 0999/12345678")
        for line in command.invoice.line_items
    )
    invoice = replace(command.invoice, line_items=lines, buyer_citizen_id="099912345678")
    result = await AssessClaim(RulesOnlyRetriever(), AnswerKeyAuditor(case), CATALOG).execute(
        replace(command, invoice=invoice)
    )

    record: dict[str, Any] = assessment_record(result, invoice.buyer_citizen_id)

    assert "0999/12345678" not in json.dumps(record, ensure_ascii=False)
    assert all(line["description"].endswith("BN [ID_NUMBER]") for line in record["lines"])
    # Dòng bị loại trừ nêu mô tả trong cả điều chỉnh tiền lẫn lý do
    assert any("BN [ID_NUMBER]" in a["detail"] for a in record["adjustments"])
    assert any("BN [ID_NUMBER]" in r["detail"] for r in record["reasons"])


async def test_record_keeps_claim_ids_and_amounts_in_details() -> None:
    result = await _assess("H2")

    assert assessment_record(result, "099912345678") == assessment_record(result)


async def test_record_is_plain_json() -> None:
    # Repository ghi JSONB bằng json chuẩn: không được còn Decimal, enum hay tuple.
    for case_id in ("H2", "M3", "E1", "H5"):
        record: dict[str, Any] = assessment_record(await _assess(case_id))
        assert json.loads(json.dumps(record)) == record
