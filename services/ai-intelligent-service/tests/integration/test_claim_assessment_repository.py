"""Bảng `claim_assessments` (migration 0003) và repository trên PostgreSQL thật.

Hàm test đồng bộ như `test_ocr_job_repository.py`: Alembic tự gọi `asyncio.run`. Test đồng thời chạy
mỗi request trong một luồng với event loop và engine riêng, như nhiều bản service chạy song song.
"""

import asyncio
import threading
from collections.abc import AsyncIterator
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager
from dataclasses import replace
from datetime import UTC, datetime
from decimal import Decimal
from typing import Any
from uuid import UUID

import pytest
from alembic import command
from alembic.config import Config
from sqlalchemy import text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.claim_assessments import NewAssessment, SaveOutcome
from insurbank_ai.application.ports.ocr_jobs import NewJob, Owner
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.persistence.claim_assessment_repository import (
    PostgresClaimAssessmentRepository,
)
from insurbank_ai.infrastructure.persistence.db import create_db_engine
from insurbank_ai.infrastructure.persistence.ocr_job_repository import PostgresOcrJobRepository
from insurbank_ai.infrastructure.system import UuidV7Generator

pytestmark = pytest.mark.integration

NOW = datetime(2026, 12, 16, 8, 0, tzinfo=UTC)
OWNER = Owner("claim-api", "user-1")
REQUESTS = 6


class FixedClock:
    def now(self) -> datetime:
        return NOW


@pytest.fixture
def db_url(alembic_config: Config, pg_url: str) -> str:
    command.upgrade(alembic_config, "head")
    return pg_url


@asynccontextmanager
async def _repository(url: str) -> AsyncIterator[tuple[PostgresClaimAssessmentRepository, AsyncEngine]]:
    engine = create_db_engine(url)
    clock = FixedClock()
    try:
        yield PostgresClaimAssessmentRepository(engine, clock, UuidV7Generator(clock)), engine
    finally:
        await engine.dispose()


async def _ocr_job(engine: AsyncEngine) -> UUID:
    clock = FixedClock()
    jobs = PostgresOcrJobRepository(engine, clock, UuidV7Generator(clock))
    view = await jobs.submit(NewJob(OWNER, InvoiceType.HOSPITAL, b"png", "a" * 64, DataClass.SYNTHETIC))
    return view.id


def _new(ocr_job_id: UUID, **overrides: Any) -> NewAssessment:
    values: dict[str, Any] = {
        "owner": OWNER,
        "idempotency_key": "key-00000001",
        "request_hash": "a" * 64,
        "claim_id": "CLM-1",
        "ocr_job_id": ocr_job_id,
        "product_version": "SK-2026.1",
        "decision": "PARTIAL",
        "claimed_amount": Decimal("1950000"),
        "covered_amount": Decimal("1100000"),
        "approved_amount": Decimal("880000"),
        "currency": "VND",
        "fraud_score": 0,
        "audit_status": "ACCEPTED",
        "model": "ollama/qwen3-vl:4b-instruct",
        "prompt_version": "claim_audit.v1",
        "result": {"decision": "PARTIAL", "approved_amount": "880000", "lines": [{"index": 0}]},
    }
    values.update(overrides)
    return NewAssessment(**values)


def test_save_then_read_by_key_and_by_id(db_url: str) -> None:
    async def scenario() -> None:
        async with _repository(db_url) as (repo, engine):
            new = _new(await _ocr_job(engine))

            outcome = await repo.save(new)

            assert outcome.created is True
            stored = outcome.stored
            assert (stored.request_hash, stored.ocr_job_id, stored.created_at) == (
                "a" * 64,
                new.ocr_job_id,
                NOW,
            )
            assert stored.result == new.result
            assert await repo.find_by_key(OWNER, "key-00000001") == stored
            assert await repo.get(stored.id, OWNER) == stored
            async with engine.connect() as conn:
                row = (await conn.execute(text("SELECT * FROM claim_assessments"))).mappings().one()
            assert (row["approved_amount"], row["currency"], row["decision"]) == (
                Decimal("880000.00"),
                "VND",
                "PARTIAL",
            )

    asyncio.run(scenario())


def test_other_owner_sees_nothing(db_url: str) -> None:
    async def scenario() -> None:
        async with _repository(db_url) as (repo, engine):
            stored = (await repo.save(_new(await _ocr_job(engine)))).stored

            for other in (Owner("claim-api", "user-2"), Owner("other-app", "user-1")):
                assert await repo.get(stored.id, other) is None
                assert await repo.find_by_key(other, "key-00000001") is None

    asyncio.run(scenario())


def test_same_key_returns_the_existing_record(db_url: str) -> None:
    async def scenario() -> None:
        async with _repository(db_url) as (repo, engine):
            job = await _ocr_job(engine)
            first = await repo.save(_new(job))

            second = await repo.save(_new(job, request_hash="b" * 64, decision="REJECT"))

            assert second == SaveOutcome(first.stored, created=False)
            other_owner = await repo.save(_new(job, owner=Owner("claim-api", "user-2")))
            assert other_owner.created is True

    asyncio.run(scenario())


def test_concurrent_saves_with_one_key_store_one_record(db_url: str) -> None:
    async def prepare() -> UUID:
        async with _repository(db_url) as (_, engine):
            return await _ocr_job(engine)

    job = asyncio.run(prepare())
    barrier = threading.Barrier(REQUESTS)

    def one_request(i: int) -> SaveOutcome:
        async def go() -> SaveOutcome:
            async with _repository(db_url) as (repo, _):
                barrier.wait()
                return await repo.save(_new(job, request_hash=f"{i:x}" * 64))

        return asyncio.run(go())

    with ThreadPoolExecutor(REQUESTS) as pool:
        outcomes = list(pool.map(one_request, range(REQUESTS)))

    assert sum(o.created for o in outcomes) == 1
    assert len({o.stored.id for o in outcomes}) == 1


@pytest.mark.parametrize(
    ("overrides", "constraint"),
    [
        ({"decision": "MAYBE"}, "ck_claim_assessments_decision"),
        ({"audit_status": "DONE"}, "ck_claim_assessments_audit_status"),
        ({"approved_amount": Decimal("-1")}, "ck_claim_assessments_amounts_non_negative"),
        ({"approved_amount": Decimal("1100001")}, "ck_claim_assessments_amount_order"),
        (
            {"covered_amount": Decimal("1950001"), "approved_amount": None},
            "ck_claim_assessments_amount_order",
        ),
        ({"fraud_score": 101}, "ck_claim_assessments_fraud_score"),
        ({"request_hash": "X" * 64}, "ck_claim_assessments_request_hash"),
        ({"idempotency_key": "short"}, "ck_claim_assessments_idempotency_key"),
        ({"currency": "vnd"}, "ck_claim_assessments_currency"),
    ],
)
def test_checks_reject_impossible_rows(db_url: str, overrides: dict[str, Any], constraint: str) -> None:
    async def scenario() -> None:
        async with _repository(db_url) as (repo, engine):
            with pytest.raises(IntegrityError, match=constraint):
                await repo.save(_new(await _ocr_job(engine), **overrides))

    asyncio.run(scenario())


def test_ocr_job_must_exist(db_url: str) -> None:
    async def scenario() -> None:
        async with _repository(db_url) as (repo, engine):
            job = await _ocr_job(engine)
            missing = replace(_new(job), ocr_job_id=UuidV7Generator(FixedClock()).new_id())
            with pytest.raises(IntegrityError, match="fk_claim_assessments_ocr_job"):
                await repo.save(missing)

    asyncio.run(scenario())


def test_downgrade_removes_only_the_new_table(alembic_config: Config, db_url: str) -> None:
    command.downgrade(alembic_config, "0002")

    async def tables() -> set[str]:
        engine = create_db_engine(db_url)
        try:
            async with engine.connect() as conn:
                rows = await conn.execute(text("SELECT tablename FROM pg_tables WHERE schemaname = 'public'"))
                return {r[0] for r in rows}
        finally:
            await engine.dispose()

    assert {"ocr_job", "policy_chunks"} <= asyncio.run(tables())
    assert "claim_assessments" not in asyncio.run(tables())
    command.upgrade(alembic_config, "head")
    assert "claim_assessments" in asyncio.run(tables())
