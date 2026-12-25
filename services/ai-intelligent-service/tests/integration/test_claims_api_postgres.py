"""API thẩm định chạy trên chuỗi thật: lifespan, PostgreSQL (migration tới head), job OCR đã SUCCEEDED trong
`ocr_job`, điều khoản đã nạp vào `policy_chunks`, tra cứu từ vựng thật. Chỉ LLM được thay bằng bản trả đáp
án (golden H2) và JWT bằng override chủ sở hữu.
"""

import asyncio
from datetime import timedelta
from decimal import Decimal
from uuid import UUID

import httpx
import pytest
from alembic import command
from alembic.config import Config
from fastapi import Request
from fastapi.testclient import TestClient
from sqlalchemy import text

from insurbank_ai.api.v1.auth import current_owner
from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.claim_audit import ClaimAuditPort
from insurbank_ai.application.ports.ocr_jobs import CompletedJob, NewJob, Owner
from insurbank_ai.core.config import Settings
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.llm.metrics import LlmMetrics
from insurbank_ai.infrastructure.persistence.db import create_db_engine
from insurbank_ai.infrastructure.persistence.ocr_job_repository import PostgresOcrJobRepository
from insurbank_ai.infrastructure.system import SystemClock, UuidV7Generator
from insurbank_ai.ingest_clauses import ingest
from insurbank_ai.main import create_app
from tests.support.assessment import AnswerKeyAuditor, assessment_command
from tests.support.claim_store import ocr_result
from tests.support.golden import CASES, MOCK_DATA

pytestmark = pytest.mark.integration

OWNER = Owner("claim-api", "user-a")
CASE = next(c for c in CASES if c["case_id"] == "H2")


def _owner(request: Request) -> Owner:
    return OWNER


async def _succeeded_ocr_job(url: str) -> UUID:
    engine = create_db_engine(url)
    try:
        clock = SystemClock()
        jobs = PostgresOcrJobRepository(engine, clock, UuidV7Generator(clock))
        view = await jobs.submit(NewJob(OWNER, InvoiceType.HOSPITAL, b"png", "b" * 64, DataClass.SYNTHETIC))
        claimed = await jobs.claim(lease=timedelta(minutes=5))
        assert claimed is not None and claimed.id == view.id
        result = ocr_result(assessment_command(CASE))
        done = CompletedJob(result, "{}", "fake", "fake-model", None, "invoice.v1", None)
        assert await jobs.complete(claimed, done)
        return view.id
    finally:
        await engine.dispose()


async def _rows(url: str) -> list[tuple[str, Decimal, str]]:
    engine = create_db_engine(url)
    try:
        async with engine.connect() as conn:
            result = await conn.execute(
                text("SELECT decision, approved_amount, audit_status FROM claim_assessments")
            )
            return [(r[0], r[1], r[2]) for r in result]
    finally:
        await engine.dispose()


def test_assess_end_to_end_on_postgres(
    alembic_config: Config, pg_url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    command.upgrade(alembic_config, "head")
    asyncio.run(ingest(MOCK_DATA / "policy-rules", pg_url))
    job_id = asyncio.run(_succeeded_ocr_job(pg_url))
    auditor = AnswerKeyAuditor(CASE)

    async def answer_key(
        settings: Settings, client: httpx.AsyncClient, metrics: LlmMetrics
    ) -> ClaimAuditPort:
        return auditor

    monkeypatch.setattr("insurbank_ai.main.configure_logging", lambda: None)
    monkeypatch.setattr("insurbank_ai.main._build_auditor", answer_key)
    app = create_app(Settings(database_url=pg_url))
    app.dependency_overrides[current_owner] = _owner
    effective = assessment_command(CASE).policy_effective_at
    assert effective is not None
    body = {
        "claimId": CASE["claim_id"],
        "productVersion": CASE["product_version"],
        "ocrJobId": str(job_id),
        "policy": {"effectiveAt": effective.isoformat()},
    }
    headers = {"Idempotency-Key": "it-key-0001"}

    with TestClient(app) as client:
        created = client.post("/v1/claims/assess", json=body, headers=headers)
        replayed = client.post("/v1/claims/assess", json=body, headers=headers)
        got = client.get(created.headers["Location"])

    assert created.status_code == 201, created.text
    assessment = created.json()
    assert (assessment["decision"], assessment["approvedAmount"]) == ("PARTIAL", "880000")
    assert assessment["lines"][4]["exclusionClauseId"] == "SK-5.1"
    # Tra cứu thật đưa đủ danh sách loại trừ của phiên bản vào ngữ cảnh LLM.
    assert {"SK-5.1", "SK-5.2", "SK-5.3"} <= set(assessment["audit"]["contextClauses"])
    assert (replayed.status_code, replayed.headers["Idempotent-Replayed"]) == (201, "true")
    assert replayed.json() == assessment
    assert got.json() == assessment
    assert len(auditor.contexts) == 1
    assert asyncio.run(_rows(pg_url)) == [("PARTIAL", Decimal("880000.00"), "ACCEPTED")]
