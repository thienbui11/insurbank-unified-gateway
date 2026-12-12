"""Fixture cho test tích hợp: PostgreSQL thật (pgvector) qua Testcontainers, cần Docker."""

import asyncio
import uuid
from collections.abc import Iterator
from pathlib import Path

import pytest
from alembic.config import Config
from sqlalchemy import text
from sqlalchemy.ext.asyncio import create_async_engine
from testcontainers.community.postgres import PostgresContainer

SERVICE_DIR = Path(__file__).resolve().parents[2]


@pytest.fixture(scope="session")
def _pg_server() -> Iterator[str]:
    """Một container cho cả phiên; mỗi test lấy database riêng từ `pg_url`."""
    with PostgresContainer("pgvector/pgvector:pg16", driver="asyncpg") as pg:
        yield pg.get_connection_url()


@pytest.fixture
def pg_url(_pg_server: str) -> Iterator[str]:
    """URL asyncpg tới một database rỗng, tạo mới cho từng test."""
    name = f"ai_{uuid.uuid4().hex[:12]}"

    async def _admin(sql: str) -> None:
        engine = create_async_engine(_pg_server, isolation_level="AUTOCOMMIT")
        try:
            async with engine.connect() as conn:
                await conn.execute(text(sql))
        finally:
            await engine.dispose()

    asyncio.run(_admin(f'CREATE DATABASE "{name}"'))
    try:
        yield _pg_server.rsplit("/", 1)[0] + "/" + name
    finally:
        asyncio.run(_admin(f'DROP DATABASE IF EXISTS "{name}" WITH (FORCE)'))


@pytest.fixture
def alembic_config(pg_url: str, monkeypatch: pytest.MonkeyPatch) -> Config:
    """Cấu hình Alembic trỏ vào database của test (env.py đọc `DATABASE_URL`)."""
    monkeypatch.setenv("DATABASE_URL", pg_url)
    cfg = Config(str(SERVICE_DIR / "alembic.ini"))
    cfg.set_main_option("script_location", str(SERVICE_DIR / "alembic"))
    return cfg
