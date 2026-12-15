"""Repository job OCR trên PostgreSQL thật: nhận job có hạn giữ, ghi kết quả đúng một lần, chống trùng.

Test là hàm đồng bộ (như `test_migrations.py`): Alembic tự gọi `asyncio.run`, nên phần bất đồng bộ
của mỗi test chạy qua `asyncio.run` riêng. Test đồng thời chạy mỗi "worker" trong một luồng với event
loop và engine (pool kết nối) riêng, giống nhiều bản service chạy song song, và chờ nhau ở `Barrier`
để các lệnh SQL thật sự chồng lên nhau ở phía database.
"""

import asyncio
import hashlib
import threading
from collections.abc import AsyncIterator, Callable, Coroutine
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager
from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import UUID

import pytest
from alembic import command
from alembic.config import Config
from sqlalchemy import text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.ocr_jobs import (
    ClaimedJob,
    CompletedJob,
    ExtractorAudit,
    JobStatus,
    NewJob,
    Owner,
)
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.persistence.db import create_db_engine
from insurbank_ai.infrastructure.persistence.ocr_job_repository import PostgresOcrJobRepository
from insurbank_ai.infrastructure.system import UuidV7Generator

pytestmark = pytest.mark.integration

NOW = datetime(2026, 12, 11, 8, 0, tzinfo=UTC)
LEASE = timedelta(minutes=5)
OWNER = Owner(client_id="claims-portal", subject="user-1")
WORKERS = 4
JOBS = 20


class FakeClock:
    """Đồng hồ điều khiển được; đọc từ nhiều luồng là an toàn (chỉ test chính tiến giờ)."""

    def __init__(self, now: datetime) -> None:
        self._now = now

    def now(self) -> datetime:
        return self._now

    def advance(self, delta: timedelta) -> None:
        self._now += delta


@pytest.fixture
def db_url(alembic_config: Config, pg_url: str) -> str:
    """Database riêng của test, đã migrate tới head (độc lập thứ tự chạy test)."""
    command.upgrade(alembic_config, "head")
    return pg_url


@pytest.fixture
def clock() -> FakeClock:
    return FakeClock(NOW)


@asynccontextmanager
async def _repository(
    url: str, clock: FakeClock
) -> AsyncIterator[tuple[PostgresOcrJobRepository, AsyncEngine]]:
    """Một "bản service": engine riêng (pool kết nối riêng) + repository."""
    engine = create_db_engine(url)
    try:
        yield PostgresOcrJobRepository(engine, clock, UuidV7Generator(clock)), engine
    finally:
        await engine.dispose()


def _new_job(image: bytes, owner: Owner = OWNER, invoice_type: InvoiceType = InvoiceType.HOSPITAL) -> NewJob:
    return NewJob(
        owner=owner,
        invoice_type=invoice_type,
        image=image,
        image_sha256=hashlib.sha256(image).hexdigest(),
        data_class=DataClass.SYNTHETIC,
    )


def _done(marker: str = "ok") -> CompletedJob:
    return CompletedJob(
        result={"extraction": {"total_amount": "16300000"}, "marker": marker, "review_required": False},
        raw_output='{"total_amount": 16300000}',
        extractor_id="ollama",
        model="qwen3-vl:8b-instruct",
        model_digest="sha256:abc",
        prompt_version="invoice.v1",
        fallback_reason="RATE_LIMITED",
    )


async def _row(engine: AsyncEngine, job_id: UUID) -> dict[str, Any]:
    async with engine.connect() as conn:
        result = await conn.execute(text("SELECT * FROM ocr_job WHERE id = :id"), {"id": job_id})
        return dict(result.mappings().one())


async def _count(engine: AsyncEngine, where: str = "TRUE") -> int:
    async with engine.connect() as conn:
        return int((await conn.execute(text(f"SELECT count(*) FROM ocr_job WHERE {where}"))).scalar_one())  # noqa: S608


def _in_parallel[T](count: int, body: Callable[[int, threading.Barrier], Coroutine[Any, Any, T]]) -> list[T]:
    """Chạy `count` worker, mỗi worker một luồng + event loop riêng, xuất phát cùng lúc ở `Barrier`."""
    barrier = threading.Barrier(count)

    def run(index: int) -> T:
        return asyncio.run(body(index, barrier))

    with ThreadPoolExecutor(max_workers=count) as pool:
        return list(pool.map(run, range(count)))


def test_concurrent_workers_complete_each_job_exactly_once(db_url: str, clock: FakeClock) -> None:
    async def seed() -> list[UUID]:
        async with _repository(db_url, clock) as (repo, _):
            return [(await repo.submit(_new_job(f"invoice-{n}".encode()))).id for n in range(JOBS)]

    submitted = asyncio.run(seed())

    async def worker(_: int, barrier: threading.Barrier) -> list[tuple[UUID, bool]]:
        outcomes: list[tuple[UUID, bool]] = []
        async with _repository(db_url, clock) as (repo, engine):
            async with engine.connect() as conn:  # mở sẵn kết nối để xuất phát cùng lúc thật sự
                await conn.execute(text("SELECT 1"))
            await asyncio.to_thread(barrier.wait, 30)
            while (job := await repo.claim(LEASE)) is not None:
                await asyncio.sleep(0)  # "gọi model": nhường lượt để các worker xen kẽ
                outcomes.append((job.id, await repo.complete(job, _done(str(job.id)))))
        return outcomes

    outcomes = [o for per_worker in _in_parallel(WORKERS, worker) for o in per_worker]

    claimed = [job_id for job_id, _ in outcomes]
    assert sorted(claimed) == sorted(submitted)  # mỗi job được nhận đúng một lần, không sót
    assert [ok for _, ok in outcomes].count(True) == JOBS

    async def check() -> None:
        async with _repository(db_url, clock) as (_, engine):
            assert await _count(engine, "status = 'SUCCEEDED' AND attempts = 1 AND image IS NULL") == JOBS
            for job_id in submitted:
                assert (await _row(engine, job_id))["result"]["marker"] == str(job_id)

    asyncio.run(check())


def test_expired_lease_is_reclaimed_and_stale_complete_is_rejected(db_url: str, clock: FakeClock) -> None:
    async def scenario() -> None:
        async with _repository(db_url, clock) as (repo, engine):
            view = await repo.submit(_new_job(b"invoice"))
            first = await repo.claim(LEASE)
            assert first is not None
            assert (first.id, first.attempts) == (view.id, 1)

            # Còn trong hạn giữ: không worker nào nhận được.
            clock.advance(LEASE - timedelta(seconds=1))
            assert await repo.claim(LEASE) is None

            # Đúng thời điểm hết hạn giữ (locked_until <= now): nhận lại được, token mới.
            clock.advance(timedelta(seconds=1))
            second = await repo.claim(LEASE)
            assert second is not None
            assert second.id == view.id
            assert second.attempts == 2
            assert second.lease_token != first.lease_token

            # Worker cũ ghi muộn: mọi lệnh ghi đều bị từ chối, không đổi dữ liệu.
            assert await repo.complete(first, _done("stale")) is False
            assert await repo.fail(first, "EXTRACTION_UNPARSEABLE", "raw") is False
            assert await repo.release(first, timedelta(seconds=30)) is False
            row = await _row(engine, view.id)
            assert row["status"] == JobStatus.PROCESSING
            assert row["lease_token"] == second.lease_token

            assert await repo.complete(second, _done("fresh")) is True
            assert await repo.complete(second, _done("again")) is False  # đã kết thúc
            row = await _row(engine, view.id)
            assert row["status"] == JobStatus.SUCCEEDED
            assert row["result"]["marker"] == "fresh"

    asyncio.run(scenario())


def test_worker_crash_after_model_reply_is_recovered(db_url: str, clock: FakeClock) -> None:
    async def scenario() -> None:
        async with _repository(db_url, clock) as (repo_b, engine):
            view = await repo_b.submit(_new_job(b"invoice"))

            # Worker A nhận job, model đã trả lời, rồi tiến trình chết trước khi ghi kết quả:
            # engine của A bị đóng, không complete/release.
            async with _repository(db_url, clock) as (repo_a, _):
                crashed = await repo_a.claim(LEASE)
                assert crashed is not None

            assert await repo_b.claim(LEASE) is None  # hạn giữ của A chưa hết
            clock.advance(LEASE + timedelta(seconds=1))
            recovered = await repo_b.claim(LEASE)
            assert recovered is not None
            assert (recovered.id, recovered.attempts) == (view.id, 2)
            assert recovered.image == b"invoice"  # ảnh còn nguyên để xử lý lại

            assert await repo_b.complete(recovered, _done()) is True
            assert (await _row(engine, view.id))["status"] == JobStatus.SUCCEEDED

    asyncio.run(scenario())


def test_exhausted_job_with_expired_lease_fails_as_attempts_exhausted(db_url: str, clock: FakeClock) -> None:
    async def scenario() -> None:
        async with _repository(db_url, clock) as (repo, engine):
            view = await repo.submit(_new_job(b"invoice"))
            for attempt in (1, 2, 3):  # worker chết sau mỗi lần nhận
                job = await repo.claim(LEASE)
                assert job is not None
                assert job.attempts == attempt
                assert await repo.expire_exhausted() == 0  # còn trong hạn giữ
                clock.advance(LEASE)

            assert await repo.claim(LEASE) is None  # đã đủ 3 lần, không nhận nữa
            assert await repo.expire_exhausted() == 1
            assert await repo.expire_exhausted() == 0

            row = await _row(engine, view.id)
            assert row["status"] == JobStatus.FAILED
            assert row["failure_reason"] == "ATTEMPTS_EXHAUSTED"
            assert row["image"] is None
            assert row["lease_token"] is None
            assert row["completed_at"] == clock.now()

    asyncio.run(scenario())


def test_concurrent_submit_same_image_returns_one_job(db_url: str, clock: FakeClock) -> None:
    job = _new_job(b"same-invoice")

    async def submitter(_: int, barrier: threading.Barrier) -> UUID:
        async with _repository(db_url, clock) as (repo, engine):
            async with engine.connect() as conn:
                await conn.execute(text("SELECT 1"))
            await asyncio.to_thread(barrier.wait, 30)
            return (await repo.submit(job)).id

    ids = _in_parallel(8, submitter)

    assert len(set(ids)) == 1

    async def check() -> None:
        async with _repository(db_url, clock) as (repo, engine):
            assert await _count(engine) == 1
            # Gửi lại tuần tự cũng trả đúng job đó; khác chủ hoặc khác loại hóa đơn là job khác.
            assert (await repo.submit(job)).id == ids[0]
            other_subject = _new_job(b"same-invoice", owner=Owner(OWNER.client_id, "user-2"))
            assert (await repo.submit(other_subject)).id != ids[0]
            other_type = _new_job(b"same-invoice", invoice_type=InvoiceType.GARAGE)
            assert (await repo.submit(other_type)).id != ids[0]

    asyncio.run(check())


def test_submit_propagates_other_integrity_errors(db_url: str, clock: FakeClock) -> None:
    async def scenario() -> None:
        async with _repository(db_url, clock) as (repo, engine):
            # Ảnh quá 5 MB vi phạm ck_ocr_job_image_size: không được nuốt như trùng ảnh.
            with pytest.raises(IntegrityError, match="ck_ocr_job_image_size"):
                await repo.submit(_new_job(b"x" * (5_242_880 + 1)))
            assert await _count(engine) == 0

    asyncio.run(scenario())


def test_get_hides_other_owners_job(db_url: str, clock: FakeClock) -> None:
    async def scenario() -> None:
        async with _repository(db_url, clock) as (repo, _):
            submitted = await repo.submit(_new_job(b"invoice"))

            view = await repo.get(submitted.id, OWNER)
            assert view is not None
            assert view.id == submitted.id
            assert view.status == JobStatus.PENDING
            assert view.created_at == NOW
            assert view.data_class == DataClass.SYNTHETIC
            assert (view.completed_at, view.result, view.extractor, view.purged_at) == (
                None,
                None,
                None,
                None,
            )

            assert await repo.get(submitted.id, Owner(OWNER.client_id, "user-2")) is None
            assert await repo.get(submitted.id, Owner("other-app", OWNER.subject)) is None
            assert await repo.get(UuidV7Generator(clock).new_id(), OWNER) is None

    asyncio.run(scenario())


def test_claim_takes_oldest_job_first(db_url: str, clock: FakeClock) -> None:
    async def scenario() -> None:
        async with _repository(db_url, clock) as (repo, _):
            ids = []
            for n in range(3):
                ids.append((await repo.submit(_new_job(f"invoice-{n}".encode()))).id)
                clock.advance(timedelta(seconds=1))

            claimed: list[ClaimedJob] = []
            while (job := await repo.claim(LEASE)) is not None:
                claimed.append(job)
            assert [job.id for job in claimed] == ids
            assert claimed[0].invoice_type == InvoiceType.HOSPITAL
            assert claimed[0].data_class == DataClass.SYNTHETIC
            assert claimed[0].image == b"invoice-0"

    asyncio.run(scenario())


def test_release_backs_off_then_fails_on_third_attempt(db_url: str, clock: FakeClock) -> None:
    async def scenario() -> None:
        async with _repository(db_url, clock) as (repo, engine):
            view = await repo.submit(_new_job(b"invoice"))

            for attempt, backoff in ((1, timedelta(seconds=30)), (2, timedelta(minutes=2))):
                job = await repo.claim(LEASE)
                assert job is not None
                assert job.attempts == attempt
                assert await repo.release(job, backoff) is True
                row = await _row(engine, view.id)
                assert row["status"] == JobStatus.PENDING
                assert row["locked_until"] == clock.now() + backoff
                assert row["lease_token"] is None
                assert row["image"] == b"invoice"

                # Chưa tới giờ thử lại thì không nhận được.
                clock.advance(backoff - timedelta(seconds=1))
                assert await repo.claim(LEASE) is None
                clock.advance(timedelta(seconds=1))

            last = await repo.claim(LEASE)
            assert last is not None
            assert last.attempts == 3
            assert await repo.release(last, timedelta(minutes=2)) is True

            row = await _row(engine, view.id)
            assert row["status"] == JobStatus.FAILED
            assert row["failure_reason"] == "EXTRACTORS_UNAVAILABLE"
            assert row["image"] is None
            assert row["locked_until"] is None
            assert row["completed_at"] == clock.now()
            clock.advance(timedelta(hours=1))
            assert await repo.claim(LEASE) is None

            # FAILED không chặn gửi lại cùng ảnh: job mới.
            assert (await repo.submit(_new_job(b"invoice"))).id != view.id

    asyncio.run(scenario())


def test_complete_clears_image(db_url: str, clock: FakeClock) -> None:
    async def scenario() -> None:
        async with _repository(db_url, clock) as (repo, engine):
            view = await repo.submit(_new_job(b"invoice"))
            job = await repo.claim(LEASE)
            assert job is not None
            clock.advance(timedelta(seconds=40))

            assert await repo.complete(job, _done()) is True

            row = await _row(engine, view.id)
            assert row["image"] is None
            assert row["status"] == JobStatus.SUCCEEDED
            assert row["raw_output"] == '{"total_amount": 16300000}'
            assert row["lease_token"] is None
            assert row["locked_until"] is None
            assert row["completed_at"] == row["updated_at"] == NOW + timedelta(seconds=40)

            got = await repo.get(view.id, OWNER)
            assert got is not None
            assert got.status == JobStatus.SUCCEEDED
            assert got.result == _done().result
            assert got.completed_at == NOW + timedelta(seconds=40)
            assert got.extractor == {
                "extractor_id": "ollama",
                "model": "qwen3-vl:8b-instruct",
                "model_digest": "sha256:abc",
                "prompt_version": "invoice.v1",
                "fallback_reason": "RATE_LIMITED",
            }

    asyncio.run(scenario())


def test_fail_stores_reason_and_raw_output_and_clears_image(db_url: str, clock: FakeClock) -> None:
    async def scenario() -> None:
        async with _repository(db_url, clock) as (repo, engine):
            view = await repo.submit(_new_job(b"invoice"))
            job = await repo.claim(LEASE)
            assert job is not None

            assert await repo.fail(job, "EXTRACTION_UNPARSEABLE", "not json") is True

            row = await _row(engine, view.id)
            assert (row["status"], row["failure_reason"], row["raw_output"]) == (
                JobStatus.FAILED,
                "EXTRACTION_UNPARSEABLE",
                "not json",
            )
            assert row["image"] is None
            assert row["completed_at"] == NOW

    asyncio.run(scenario())


def test_fail_with_extractor_audit_keeps_it_visible_after_purge(db_url: str, clock: FakeClock) -> None:
    audit = ExtractorAudit("ollama", "qwen3-vl:8b-instruct", "abc", "v1", "GEMINI_RATE_LIMITED")

    async def scenario() -> None:
        async with _repository(db_url, clock) as (repo, _engine):
            view = await repo.submit(_new_job(b"unparseable"))
            job = await repo.claim(LEASE)
            assert job is not None

            assert await repo.fail(job, "EXTRACTION_UNPARSEABLE", "{", audit) is True

            expected = {
                "extractor_id": "ollama",
                "model": "qwen3-vl:8b-instruct",
                "model_digest": "abc",
                "prompt_version": "v1",
                "fallback_reason": "GEMINI_RATE_LIMITED",
            }
            failed = await repo.get(view.id, OWNER)
            assert failed is not None
            assert (failed.status, failed.failure_reason) == (JobStatus.FAILED, "EXTRACTION_UNPARSEABLE")
            assert failed.extractor == expected

            clock.advance(timedelta(days=8))
            assert await repo.purge(timedelta(days=7)) == 1
            purged = await repo.get(view.id, OWNER)
            assert purged is not None and purged.purged_at is not None
            assert purged.extractor == expected
            # Nhãn ảnh còn sau khi dọn: thẩm định vẫn cần biết có được gửi Gemini không.
            assert purged.data_class == DataClass.SYNTHETIC

    asyncio.run(scenario())


def test_purge_clears_payload_keeps_audit_columns(db_url: str, clock: FakeClock) -> None:
    retention = timedelta(days=7)

    async def finish(repo: PostgresOcrJobRepository, image: bytes, succeed: bool) -> UUID:
        view = await repo.submit(_new_job(image))
        job = await repo.claim(LEASE)
        assert job is not None
        if succeed:
            assert await repo.complete(job, _done()) is True
        else:
            assert await repo.fail(job, "EXTRACTION_UNPARSEABLE", "not json") is True
        return view.id

    async def scenario() -> None:
        async with _repository(db_url, clock) as (repo, engine):
            succeeded = await finish(repo, b"old-ok", succeed=True)
            failed = await finish(repo, b"old-failed", succeed=False)
            clock.advance(timedelta(days=3))
            recent = await finish(repo, b"recent-ok", succeed=True)
            pending = (await repo.submit(_new_job(b"pending"))).id  # chèn sau cùng để `finish` không nhận nó

            clock.advance(timedelta(days=4))  # job cũ kết thúc đúng 7 ngày trước
            assert await repo.purge(retention) == 2
            assert await repo.purge(retention) == 0  # đã dọn thì không dọn lại

            row = await _row(engine, succeeded)
            assert (row["image"], row["result"], row["raw_output"]) == (None, None, None)
            assert row["purged_at"] == clock.now()
            assert row["status"] == JobStatus.SUCCEEDED
            assert row["completed_at"] == NOW
            assert row["image_sha256"] == hashlib.sha256(b"old-ok").hexdigest()
            assert (row["extractor_id"], row["model"], row["model_digest"]) == (
                "ollama",
                "qwen3-vl:8b-instruct",
                "sha256:abc",
            )
            assert (row["prompt_version"], row["fallback_reason"]) == ("invoice.v1", "RATE_LIMITED")

            row = await _row(engine, failed)
            assert (row["raw_output"], row["purged_at"]) == (None, clock.now())
            assert (row["status"], row["failure_reason"]) == (JobStatus.FAILED, "EXTRACTION_UNPARSEABLE")

            assert (await _row(engine, recent))["purged_at"] is None
            assert (await _row(engine, recent))["result"] is not None
            assert (await _row(engine, pending))["image"] == b"pending"

            view = await repo.get(succeeded, OWNER)
            assert view is not None
            assert (view.status, view.result, view.purged_at) == (JobStatus.SUCCEEDED, None, clock.now())
            assert view.extractor is not None
            assert view.extractor["model"] == "qwen3-vl:8b-instruct"

            # Job đã dọn không chặn gửi lại cùng ảnh.
            assert (await repo.submit(_new_job(b"old-ok"))).id != succeeded

    asyncio.run(scenario())
