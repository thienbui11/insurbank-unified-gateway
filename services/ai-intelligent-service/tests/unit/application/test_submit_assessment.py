"""Use case nộp thẩm định: idempotency, đọc job OCR của đúng chủ sở hữu, lưu bản ghi.

Thiết kế tuần 8, mục 12.
"""

import dataclasses
from datetime import UTC, datetime
from typing import Any, cast
from uuid import uuid4

import pytest

from insurbank_ai.application.claim.assess_claim import AssessClaim, AssessClaimCommand
from insurbank_ai.application.claim.submit_assessment import (
    ClaimFacts,
    IdempotencyKeyReusedError,
    InvoiceTypeMismatchError,
    OcrJobFailedError,
    OcrJobNotFoundError,
    OcrJobNotReadyError,
    OcrResultPurgedError,
    SubmitAssessment,
    SubmitClaimAssessment,
)
from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.claim_assessments import StoredAssessment
from insurbank_ai.application.ports.ocr_jobs import JobStatus, Owner
from insurbank_ai.domain.policy.benefits import UnknownProductVersionError
from tests.support.assessment import CATALOG, AnswerKeyAuditor, RulesOnlyRetriever, assessment_command
from tests.support.claim_store import InMemoryAssessments, InMemoryOcrJobs, finished_job, ocr_result
from tests.support.golden import CASES

OWNER = Owner("claim-api", "user-1")
OTHER = Owner("claim-api", "user-2")
NOW = datetime(2026, 12, 16, 8, 0, tzinfo=UTC)


def _case(case_id: str) -> dict[str, Any]:
    return next(c for c in CASES if c["case_id"] == case_id)


def _facts(command: AssessClaimCommand) -> ClaimFacts:
    return ClaimFacts(**{f.name: getattr(command, f.name) for f in dataclasses.fields(ClaimFacts)})


class Setup:
    def __init__(self, case_id: str, *, result: dict[str, object] | None = None, **job: Any) -> None:
        case = _case(case_id)
        self.command = assessment_command(case)
        self.job = finished_job(ocr_result(self.command) if result is None else result, **job)
        self.jobs = InMemoryOcrJobs((OWNER, self.job))
        self.assessments = InMemoryAssessments()
        self.auditor = AnswerKeyAuditor(case)
        self.submit = SubmitClaimAssessment(
            self.jobs, self.assessments, AssessClaim(RulesOnlyRetriever(), self.auditor, CATALOG)
        )

    def request(self, **overrides: Any) -> SubmitAssessment:
        values: dict[str, Any] = {
            "owner": OWNER,
            "idempotency_key": "key-00000001",
            "request_hash": "a" * 64,
            "claim_id": self.command.claim_id,
            "product_version": self.command.product_version,
            "ocr_job_id": self.job.id,
            "facts": _facts(self.command),
        }
        values.update(overrides)
        return SubmitAssessment(**values)


async def test_assesses_the_ocr_result_and_stores_the_record() -> None:
    s = Setup("H2")

    outcome = await s.submit(s.request())

    assert outcome.replayed is False
    assert outcome.stored.result["decision"] == "PARTIAL"
    [saved] = s.assessments.saved
    assert (saved.owner, saved.idempotency_key, saved.request_hash) == (OWNER, "key-00000001", "a" * 64)
    assert (saved.claim_id, saved.ocr_job_id) == (s.command.claim_id, s.job.id)
    assert saved.product_version == "SK-2026.1"
    assert (saved.decision, str(saved.claimed_amount), str(saved.approved_amount)) == (
        "PARTIAL",
        "1950000",
        "880000",
    )
    assert saved.currency == "VND"
    assert (saved.audit_status, saved.model, saved.prompt_version) == ("ACCEPTED", "answer-key", "golden")
    assert saved.fraud_score == 0


async def test_stored_report_hides_the_id_number_read_from_the_invoice() -> None:
    """In cách chữ số mà mẫu chung không nhận ra: chỉ che được nhờ số model đã đọc ở ô riêng."""
    command = assessment_command(_case("H2"))
    first, *rest = command.invoice.line_items
    line = dataclasses.replace(first, description="Khám bệnh BN 09.99.12.34.56.78")
    invoice = dataclasses.replace(command.invoice, line_items=(line, *rest), buyer_citizen_id="099912345678")
    s = Setup("H2", result=ocr_result(dataclasses.replace(command, invoice=invoice)))

    outcome = await s.submit(s.request())

    lines = cast(list[dict[str, Any]], outcome.stored.result["lines"])
    assert lines[0]["description"] == "Khám bệnh BN [ID_NUMBER]"


async def test_data_class_comes_from_the_ocr_job_not_the_client() -> None:
    s = Setup("H2", data_class=DataClass.UNMARKED)

    await s.submit(s.request())

    [context] = s.auditor.contexts
    assert context.data_class is DataClass.UNMARKED


async def test_total_amount_confidence_comes_from_the_ocrfinished_job() -> None:
    low = {"total_amount": 0.5, "plate_number": None}
    s = Setup("H2", result=ocr_result(assessment_command(_case("H2")), field_confidence=low))

    outcome = await s.submit(s.request())

    assert outcome.stored.result["decision"] == "MANUAL_REVIEW"
    assert outcome.stored.result["customer_action"] == "REQUEST_RESUBMIT_IMAGE"
    assert s.auditor.contexts == []


async def test_ocr_findings_and_verification_feed_the_fraud_score() -> None:
    command = assessment_command(_case("H2"))
    mismatch = {
        "code": "TOTAL_MISMATCH",
        "field": "total_amount",
        "expected": "1950000",
        "actual": "2950000",
    }
    result = ocr_result(
        command,
        findings=[mismatch],
        verification={"status": "MISMATCH", "mismatched_fields": ["total_amount"]},
    )
    s = Setup("H2", result=result)

    outcome = await s.submit(s.request())

    fraud: Any = outcome.stored.result["fraud"]
    assert {sig["code"] for sig in fraud["signals"]} >= {"SUM_MISMATCH", "EINVOICE_MISMATCH"}


async def test_same_key_and_same_request_replays_without_assessing_again() -> None:
    s = Setup("H2")
    first = await s.submit(s.request())
    s.jobs.jobs.clear()  # bản ghi đã lưu đủ để trả lại, kể cả khi job OCR đã bị dọn

    second = await s.submit(s.request())

    assert second.replayed is True
    assert second.stored == first.stored
    assert len(s.auditor.contexts) == 1


async def test_same_key_with_a_different_request_is_rejected() -> None:
    s = Setup("H2")
    await s.submit(s.request())

    with pytest.raises(IdempotencyKeyReusedError):
        await s.submit(s.request(request_hash="b" * 64))


async def test_key_is_scoped_to_the_owner() -> None:
    s = Setup("H2")
    s.jobs.jobs[s.job.id] = (OTHER, s.job)
    await s.submit(s.request(owner=OTHER))
    s.jobs.jobs[s.job.id] = (OWNER, s.job)

    outcome = await s.submit(s.request(request_hash="b" * 64))

    assert outcome.replayed is False
    assert len(s.assessments.saved) == 2


@pytest.mark.parametrize(("winner_hash", "replayed"), [("a" * 64, True), ("b" * 64, None)])
async def test_concurrent_request_with_the_same_key_wins(winner_hash: str, replayed: bool | None) -> None:
    s = Setup("H2")
    winner = StoredAssessment(uuid4(), winner_hash, s.job.id, NOW, {"decision": "PARTIAL"})
    s.assessments.preempt = winner

    if replayed is None:
        with pytest.raises(IdempotencyKeyReusedError):
            await s.submit(s.request())
        return
    outcome = await s.submit(s.request())
    assert (outcome.stored, outcome.replayed) == (winner, True)


async def test_ocr_job_of_another_owner_is_not_found() -> None:
    s = Setup("H2")

    with pytest.raises(OcrJobNotFoundError):
        await s.submit(s.request(owner=OTHER))
    with pytest.raises(OcrJobNotFoundError):
        await s.submit(s.request(ocr_job_id=uuid4()))
    assert s.assessments.saved == []


@pytest.mark.parametrize("status", [JobStatus.PENDING, JobStatus.PROCESSING])
async def test_unfinished_ocr_job_is_not_ready(status: JobStatus) -> None:
    s = Setup("H2", status=status, completed_at=None)

    with pytest.raises(OcrJobNotReadyError):
        await s.submit(s.request())


async def test_failed_ocr_job_cannot_be_assessed() -> None:
    s = Setup("H2", status=JobStatus.FAILED, failure_reason="EXTRACTION_UNPARSEABLE")

    with pytest.raises(OcrJobFailedError):
        await s.submit(s.request())


async def test_purged_ocr_result_cannot_be_assessed() -> None:
    s = Setup("H2", purged_at=NOW)
    s.jobs.jobs[s.job.id] = (OWNER, dataclasses.replace(s.job, result=None))

    with pytest.raises(OcrResultPurgedError):
        await s.submit(s.request())


async def test_unknown_product_version_is_rejected_before_reading_thefinished_job() -> None:
    s = Setup("H2")
    s.jobs.jobs.clear()

    with pytest.raises(UnknownProductVersionError):
        await s.submit(s.request(product_version="SK-1999.1"))


@pytest.mark.parametrize(("case_id", "product_version"), [("H2", "XE-2026.1"), ("M1", "SK-2026.1")])
async def test_invoice_type_must_match_the_line_of_business(case_id: str, product_version: str) -> None:
    s = Setup(case_id)

    with pytest.raises(InvoiceTypeMismatchError):
        await s.submit(s.request(product_version=product_version))
    assert s.auditor.contexts == []
