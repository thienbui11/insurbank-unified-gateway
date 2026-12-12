"""Migration `ocr_job`: bảng, ràng buộc và partial unique index trên PostgreSQL thật.

Test là hàm đồng bộ vì `env.py` tự gọi `asyncio.run`; truy vấn kiểm tra cũng chạy qua `asyncio.run`.
"""

import asyncio
import uuid
from datetime import UTC, datetime
from typing import Any

import pytest
from alembic import command
from alembic.config import Config
from sqlalchemy import text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import create_async_engine

pytestmark = pytest.mark.integration

NOW = datetime(2026, 12, 11, 8, 0, tzinfo=UTC)
SHA_A = "a" * 64

_INSERT = text(
    """
    INSERT INTO ocr_job (id, client_id, subject, invoice_type, image_sha256, data_class, status,
                         attempts, failure_reason, result, purged_at, created_at, updated_at)
    VALUES (:id, :client_id, :subject, :invoice_type, :sha, :data_class, :status,
            :attempts, :failure_reason, CAST(:result AS jsonb), :purged_at, :now, :now)
    """
)


def _run(pg_url: str, sql: Any, params: dict[str, Any] | None = None) -> list[Any]:
    async def go() -> list[Any]:
        engine = create_async_engine(pg_url)
        try:
            async with engine.begin() as conn:
                result = await conn.execute(sql, params or {})
                return list(result.all()) if result.returns_rows else []
        finally:
            await engine.dispose()

    return asyncio.run(go())


def _insert_job(pg_url: str, **overrides: Any) -> None:
    params: dict[str, Any] = {
        "id": uuid.uuid4(),
        "client_id": "client-1",
        "subject": "user-1",
        "invoice_type": "HOSPITAL",
        "sha": SHA_A,
        "data_class": "SYNTHETIC",
        "status": "PENDING",
        "attempts": 0,
        "failure_reason": None,
        "result": None,
        "purged_at": None,
        "now": NOW,
    }
    params.update(overrides)
    _run(pg_url, _INSERT, params)


def _tables(pg_url: str) -> set[str]:
    rows = _run(pg_url, text("SELECT tablename FROM pg_tables WHERE schemaname = 'public'"))
    return {r[0] for r in rows}


def test_upgrade_from_empty_creates_ocr_job(alembic_config: Config, pg_url: str) -> None:
    command.upgrade(alembic_config, "head")

    assert "ocr_job" in _tables(pg_url)
    constraints = {
        r[0]
        for r in _run(pg_url, text("SELECT conname FROM pg_constraint WHERE conrelid = 'ocr_job'::regclass"))
    }
    assert {
        "ck_ocr_job_status",
        "ck_ocr_job_invoice_type",
        "ck_ocr_job_data_class",
        "ck_ocr_job_attempts",
        "ck_ocr_job_failed_has_reason",
        "ck_ocr_job_succeeded_has_result",
    } <= constraints
    indexes = {
        r[0] for r in _run(pg_url, text("SELECT indexname FROM pg_indexes WHERE tablename = 'ocr_job'"))
    }
    assert {"uq_ocr_job_active_image", "ix_ocr_job_claimable"} <= indexes


def test_checks_reject_failed_without_reason(alembic_config: Config, pg_url: str) -> None:
    command.upgrade(alembic_config, "head")

    with pytest.raises(IntegrityError, match="ck_ocr_job_failed_has_reason"):
        _insert_job(pg_url, status="FAILED", failure_reason=None)
    with pytest.raises(IntegrityError, match="ck_ocr_job_succeeded_has_result"):
        _insert_job(pg_url, status="SUCCEEDED", result=None)
    with pytest.raises(IntegrityError, match="ck_ocr_job_status"):
        _insert_job(pg_url, status="DONE")
    with pytest.raises(IntegrityError, match="ck_ocr_job_attempts"):
        _insert_job(pg_url, attempts=4)
    with pytest.raises(IntegrityError, match="ck_ocr_job_invoice_type"):
        _insert_job(pg_url, invoice_type="PHARMACY")
    with pytest.raises(IntegrityError, match="ck_ocr_job_data_class"):
        _insert_job(pg_url, data_class="REAL")

    # Hợp lệ: FAILED có lý do; SUCCEEDED có result; SUCCEEDED đã dọn dữ liệu thì không cần result.
    _insert_job(pg_url, sha="b" * 64, status="FAILED", failure_reason="ATTEMPTS_EXHAUSTED")
    _insert_job(pg_url, sha="c" * 64, status="SUCCEEDED", result="{}")
    _insert_job(pg_url, sha="d" * 64, status="SUCCEEDED", result=None, purged_at=NOW)


def test_partial_unique_allows_resubmit_after_failed_or_purged(alembic_config: Config, pg_url: str) -> None:
    command.upgrade(alembic_config, "head")

    _insert_job(pg_url)
    # Cùng (client, subject, loại, ảnh) khi job cũ còn hiệu lực: bị chặn.
    with pytest.raises(IntegrityError, match="uq_ocr_job_active_image"):
        _insert_job(pg_url)
    # Khác chủ sở hữu (cùng client, khác subject) hoặc khác loại hóa đơn: được phép.
    _insert_job(pg_url, subject="user-2")
    _insert_job(pg_url, invoice_type="GARAGE")

    # Job cũ FAILED thì không còn chặn.
    _run(
        pg_url,
        text(
            "UPDATE ocr_job SET status = 'FAILED', failure_reason = 'X' "
            "WHERE subject = 'user-1' AND invoice_type = 'HOSPITAL'"
        ),
    )
    _insert_job(pg_url)
    # Job đang hiệu lực mới lại chặn tiếp.
    with pytest.raises(IntegrityError, match="uq_ocr_job_active_image"):
        _insert_job(pg_url)

    # Job đã dọn (purged_at) thì không chặn.
    _run(
        pg_url,
        text(
            "UPDATE ocr_job SET status = 'SUCCEEDED', purged_at = :now "
            "WHERE subject = 'user-1' AND status = 'PENDING'"
        ),
        {"now": NOW},
    )
    _insert_job(pg_url)


def test_downgrade_then_upgrade(alembic_config: Config, pg_url: str) -> None:
    command.upgrade(alembic_config, "head")
    command.downgrade(alembic_config, "base")
    assert "ocr_job" not in _tables(pg_url)

    command.upgrade(alembic_config, "head")
    assert "ocr_job" in _tables(pg_url)
