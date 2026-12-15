"""API thẩm định đồng bộ với kho trong bộ nhớ, LLM giả trả đáp án (không DB, không JWT thật).

Chủ sở hữu thay bằng dependency override đọc header test `X-Test-Sub`, như `test_ocr_api.py`.
"""

import dataclasses
from pathlib import Path
from typing import Any
from uuid import uuid4

import pytest
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

from insurbank_ai.api.v1.auth import current_owner, get_jwt_verifier
from insurbank_ai.api.v1.claims import get_assessment_repository, get_submit_assessment
from insurbank_ai.application.claim.assess_claim import AssessClaim
from insurbank_ai.application.claim.submit_assessment import SubmitClaimAssessment
from insurbank_ai.application.ports.ocr_jobs import JobStatus, Owner
from insurbank_ai.core.config import ChatProvider, Settings
from insurbank_ai.main import create_app
from tests.support.assessment import CATALOG, AnswerKeyAuditor, RulesOnlyRetriever, assessment_command
from tests.support.claim_store import InMemoryAssessments, InMemoryOcrJobs, finished_job, ocr_result
from tests.support.golden import CASES

_PROBLEM_BASE = "https://insurbank.dev/problems/"
_KEY = "retry-key-0001"


def _owner_from_test_header(request: Request) -> Owner:
    return Owner(client_id="claim-api", subject=request.headers.get("X-Test-Sub", "user-a"))


class Harness:
    def __init__(self, case_id: str = "H2", **job: Any) -> None:
        case = next(c for c in CASES if c["case_id"] == case_id)
        self.command = assessment_command(case)
        self.job = finished_job(ocr_result(self.command), **job)
        self.jobs = InMemoryOcrJobs((Owner("claim-api", "user-a"), self.job))
        self.assessments = InMemoryAssessments()
        self.auditor = AnswerKeyAuditor(case)
        submit = SubmitClaimAssessment(
            self.jobs, self.assessments, AssessClaim(RulesOnlyRetriever(), self.auditor, CATALOG)
        )
        app: FastAPI = create_app(Settings())
        app.dependency_overrides[current_owner] = _owner_from_test_header
        app.dependency_overrides[get_submit_assessment] = lambda: submit
        app.dependency_overrides[get_assessment_repository] = lambda: self.assessments
        self.client = TestClient(app)

    def body(self, **overrides: Any) -> dict[str, Any]:
        c = self.command
        body: dict[str, Any] = {
            "claimId": c.claim_id,
            "productVersion": c.product_version,
            "ocrJobId": str(self.job.id),
            "policy": {
                "effectiveAt": c.policy_effective_at.isoformat() if c.policy_effective_at else None,
                "inpatientUsed": "0",
            },
        }
        body.update(overrides)
        return body

    def post(self, body: dict[str, Any], key: str | None = _KEY, sub: str = "user-a") -> Any:
        headers = {"X-Test-Sub": sub}
        if key is not None:
            headers["Idempotency-Key"] = key
        return self.client.post("/v1/claims/assess", json=body, headers=headers)


def _assert_problem(response: Any, status: int, code: str) -> None:
    assert response.status_code == status, response.text
    assert response.headers["content-type"].startswith("application/problem+json")
    body = response.json()
    assert body["type"] == _PROBLEM_BASE + code
    assert body["code"] == code.upper().replace("-", "_")


def test_post_returns_201_with_the_assessment() -> None:
    h = Harness("H2")

    response = h.post(h.body())

    assert response.status_code == 201, response.text
    body = response.json()
    assert response.headers["Location"] == f"/v1/claims/assessments/{body['assessmentId']}"
    assert response.headers["Idempotent-Replayed"] == "false"
    assert (body["claimId"], body["ocrJobId"], body["productVersion"]) == (
        h.command.claim_id,
        str(h.job.id),
        "SK-2026.1",
    )
    assert (body["decision"], body["claimedAmount"], body["approvedAmount"]) == (
        "PARTIAL",
        "1950000",
        "880000",
    )
    assert body["currency"] == "VND"
    assert body["lines"][4]["exclusionClauseId"] == "SK-5.1"
    assert body["fraud"]["score"] == 0
    assert body["audit"]["status"] == "ACCEPTED"
    assert body["audit"]["promptVersion"] == "golden"
    assert "SK-5.1" in body["citedClauses"]
    assert body["customerMessage"]


def test_retry_with_an_equivalent_body_replays_the_stored_assessment() -> None:
    h = Harness("H2")
    first = h.post(h.body()).json()
    effective = h.command.policy_effective_at
    assert effective is not None
    # Cùng thời điểm viết theo múi giờ khác và cùng số tiền viết khác: vẫn là cùng một request.
    same = h.body(policy={"effectiveAt": effective.astimezone().isoformat(), "inpatientUsed": "0.00"})

    response = h.post(same)

    assert response.status_code == 201
    assert response.headers["Idempotent-Replayed"] == "true"
    assert response.json() == first
    assert len(h.auditor.contexts) == 1


def test_same_key_with_a_different_body_is_rejected() -> None:
    h = Harness("H2")
    h.post(h.body())

    response = h.post(h.body(claimId="CLM-OTHER"))

    _assert_problem(response, 422, "idempotency-key-reused")


@pytest.mark.parametrize("key", [None, "short", "x" * 129, "has space-1"])
def test_idempotency_key_is_required_and_well_formed(key: str | None) -> None:
    h = Harness("H2")

    _assert_problem(h.post(h.body(), key=key), 400, "invalid-idempotency-key")
    assert h.assessments.saved == []


@pytest.mark.parametrize(
    "change",
    [
        {"unexpected": 1},
        {"policy": {"effectiveAt": "2026-01-01T00:00:00", "inpatientUsed": "0"}},
        {"policy": {"effectiveAt": "2026-01-01T00:00:00+07:00", "inpatientUsed": 0}},
        {"policy": {"effectiveAt": "2026-01-01T00:00:00+07:00", "inpatientUsed": "1.234"}},
        {"claimId": " "},
        {"ocrJobId": "not-a-uuid"},
        {"history": {"imagePhashSimilarity": 1.5}},
    ],
    ids=[
        "extra-field",
        "naive-datetime",
        "money-as-number",
        "three-decimals",
        "blank-claim",
        "bad-uuid",
        "ratio",
    ],
)
def test_invalid_body_is_422(change: dict[str, Any]) -> None:
    h = Harness("H2")

    _assert_problem(h.post(h.body(**change)), 422, "invalid-request")


def test_facts_from_java_reach_the_assessment() -> None:
    h = Harness("M3")
    c = h.command
    body = h.body(
        policy={
            "effectiveAt": c.policy_effective_at.isoformat() if c.policy_effective_at else None,
            "plate": c.policy_plate,
            "insuredVehicle": c.insured_vehicle,
        },
        incident={"declaredDate": c.declared_incident_date.isoformat() if c.declared_incident_date else None},
        history={
            "duplicateOfClaimId": "CLM-OLD-1",
            "imagePhashSimilarity": 0.99,
            "behavior": {"accountAgeDays": 400, "salaryCredits3m": 3, "thirdPartyCreditBeforePremium": False},
        },
    )

    response = h.post(body)

    assert response.status_code == 201, response.text
    [context] = h.auditor.contexts
    assert context.insured_vehicle == "Toyota Vios 2022"
    signals = {s["code"] for s in response.json()["fraud"]["signals"]}
    assert {"DUP_INVOICE", "IMAGE_NEAR_DUP"} <= signals


@pytest.mark.parametrize(
    ("job", "status", "code"),
    [
        ({"status": JobStatus.PROCESSING, "completed_at": None}, 409, "claim-ocr-job-not-ready"),
        (
            {"status": JobStatus.FAILED, "failure_reason": "EXTRACTION_UNPARSEABLE"},
            422,
            "claim-ocr-job-failed",
        ),
        ({"result": None}, 422, "claim-ocr-result-purged"),
    ],
)
def test_unusable_ocr_job(job: dict[str, Any], status: int, code: str) -> None:
    h = Harness("H2")
    h.jobs.jobs[h.job.id] = (Owner("claim-api", "user-a"), dataclasses.replace(h.job, **job))

    response = h.post(h.body())

    _assert_problem(response, status, code)
    if status == 409:
        assert response.headers["Retry-After"] == "5"


def test_ocr_job_of_another_owner_is_not_found() -> None:
    h = Harness("H2")

    _assert_problem(h.post(h.body(), sub="user-b"), 422, "claim-ocr-job-not-found")
    _assert_problem(
        h.post(h.body(ocrJobId=str(uuid4())), key="another-key-1"), 422, "claim-ocr-job-not-found"
    )


def test_unknown_product_version_and_wrong_invoice_type() -> None:
    h = Harness("H2")

    _assert_problem(h.post(h.body(productVersion="SK-1999.1")), 422, "claim-unknown-product-version")
    _assert_problem(
        h.post(h.body(productVersion="XE-2026.1"), key="another-key-1"), 422, "claim-invoice-type-mismatch"
    )


def test_get_returns_the_stored_assessment_to_its_owner_only() -> None:
    h = Harness("H2")
    created = h.post(h.body()).json()

    got = h.client.get(f"/v1/claims/assessments/{created['assessmentId']}", headers={"X-Test-Sub": "user-a"})

    assert got.status_code == 200
    assert got.json() == created
    for path, sub in [
        (created["assessmentId"], "user-b"),
        (str(uuid4()), "user-a"),
        ("not-a-uuid", "user-a"),
    ]:
        response = h.client.get(f"/v1/claims/assessments/{path}", headers={"X-Test-Sub": sub})
        _assert_problem(response, 404, "claim-assessment-not-found")


def test_unauthenticated_request_is_401_before_the_body_is_checked() -> None:
    h = Harness("H2")
    h.client.app.dependency_overrides.pop(current_owner)  # type: ignore[attr-defined]
    h.client.app.dependency_overrides[get_jwt_verifier] = lambda: None  # type: ignore[attr-defined]

    response = h.client.post("/v1/claims/assess", json={"unexpected": 1}, headers={"Idempotency-Key": _KEY})

    _assert_problem(response, 401, "unauthorized")


def test_lifespan_with_fake_chat_sends_every_priced_claim_to_review(monkeypatch: pytest.MonkeyPatch) -> None:
    # Adapter DB thay bằng bản trong bộ nhớ (engine dựng lười, không kết nối); phần còn lại là wiring thật.
    h = Harness("H2")
    monkeypatch.setattr("insurbank_ai.main.configure_logging", lambda: None)
    monkeypatch.setattr("insurbank_ai.main.PostgresOcrJobRepository", lambda *args: h.jobs)
    monkeypatch.setattr("insurbank_ai.main.PostgresClaimAssessmentRepository", lambda *args: h.assessments)
    monkeypatch.setattr(
        "insurbank_ai.main.PostgresLexicalClauseRetriever", lambda *args: RulesOnlyRetriever()
    )
    app = create_app(Settings(chat_provider=ChatProvider.FAKE))
    app.dependency_overrides[current_owner] = _owner_from_test_header

    with TestClient(app) as client:
        response = client.post(
            "/v1/claims/assess", json=h.body(), headers={"Idempotency-Key": _KEY, "X-Test-Sub": "user-a"}
        )

    assert response.status_code == 201, response.text
    body = response.json()
    assert (body["decision"], body["approvedAmount"]) == ("MANUAL_REVIEW", None)
    assert body["audit"]["status"] == "UNAVAILABLE"
    assert "AUDIT_UNAVAILABLE" in {r["code"] for r in body["reasons"]}


def test_service_does_not_start_without_the_price_table(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    monkeypatch.setattr("insurbank_ai.main.configure_logging", lambda: None)
    app = create_app(Settings(price_reference_path=tmp_path / "missing.csv"))

    with pytest.raises(FileNotFoundError), TestClient(app):
        pass
