"""Bản trong bộ nhớ của kho job OCR (chỉ `get`) và kho thẩm định, cho test use case và test API."""

from collections.abc import Mapping
from datetime import UTC, datetime
from typing import Any
from uuid import UUID, uuid4

from insurbank_ai.application.claim.assess_claim import AssessClaimCommand
from insurbank_ai.application.ocr.codec import invoice_to_dict
from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.claim_assessments import NewAssessment, SaveOutcome, StoredAssessment
from insurbank_ai.application.ports.ocr_jobs import JobStatus, JobView, Owner

SAVED_AT = datetime(2026, 12, 16, 8, 0, tzinfo=UTC)


def ocr_result(command: AssessClaimCommand, **overrides: Any) -> dict[str, object]:
    result: dict[str, object] = {
        "extraction": invoice_to_dict(command.invoice),
        "findings": [],
        "verification": {"status": "VERIFIED", "mismatched_fields": []},
        "field_confidence": {"total_amount": 0.97, "plate_number": command.plate_confidence},
        "confidence_table": "t",
        "review_required": False,
        "review_reasons": [],
    }
    result.update(overrides)
    return result


def finished_job(result: Mapping[str, object] | None, **overrides: Any) -> JobView:
    values: dict[str, Any] = {
        "id": uuid4(),
        "status": JobStatus.SUCCEEDED,
        "created_at": SAVED_AT,
        "completed_at": SAVED_AT,
        "failure_reason": None,
        "result": result,
        "extractor": None,
        "purged_at": None,
        "data_class": DataClass.SYNTHETIC,
    }
    values.update(overrides)
    return JobView(**values)


class InMemoryOcrJobs:
    def __init__(self, *jobs: tuple[Owner, JobView]) -> None:
        self.jobs = {job.id: (owner, job) for owner, job in jobs}

    async def get(self, job_id: UUID, owner: Owner) -> JobView | None:
        found = self.jobs.get(job_id)
        return found[1] if found is not None and found[0] == owner else None


class InMemoryAssessments:
    def __init__(self) -> None:
        self.saved: list[NewAssessment] = []
        self.rows: dict[tuple[Owner, str], StoredAssessment] = {}
        self.preempt: StoredAssessment | None = None
        """Bản ghi của một request song song chèn trước, xuất hiện ngay trước `save`."""

    async def find_by_key(self, owner: Owner, idempotency_key: str) -> StoredAssessment | None:
        return self.rows.get((owner, idempotency_key))

    async def save(self, assessment: NewAssessment) -> SaveOutcome:
        key = (assessment.owner, assessment.idempotency_key)
        if self.preempt is not None:
            self.rows[key] = self.preempt
        if key in self.rows:
            return SaveOutcome(self.rows[key], created=False)
        self.saved.append(assessment)
        stored = StoredAssessment(
            uuid4(), assessment.request_hash, assessment.ocr_job_id, SAVED_AT, assessment.result
        )
        self.rows[key] = stored
        return SaveOutcome(stored, created=True)

    async def get(self, assessment_id: UUID, owner: Owner) -> StoredAssessment | None:
        for (row_owner, _), stored in self.rows.items():
            if stored.id == assessment_id and row_owner == owner:
                return stored
        return None
