"""Môi trường Alembic cho `ai_db`: chạy bất đồng bộ (asyncpg), đọc URL từ `DATABASE_URL`.

Không có `target_metadata`: migration viết tay (không autogenerate) để ràng buộc nghiệp vụ
(CHECK, partial unique index) hiện rõ trong từng version.
Chế độ offline (`alembic upgrade head --sql`) in DDL ra stdout, không cần kết nối DB.
"""

import asyncio
import os

from alembic import context
from sqlalchemy import pool
from sqlalchemy.engine import Connection
from sqlalchemy.ext.asyncio import async_engine_from_config

from insurbank_ai.core.config import get_settings

config = context.config


def _database_url() -> str:
    """`DATABASE_URL` ưu tiên; không có thì dùng cấu hình ứng dụng (cùng mặc định local)."""
    return os.environ.get("DATABASE_URL") or get_settings().database_url


def run_migrations_offline() -> None:
    context.configure(
        url=_database_url(),
        literal_binds=True,
        dialect_opts={"paramstyle": "named"},
    )
    with context.begin_transaction():
        context.run_migrations()


def _do_run_migrations(connection: Connection) -> None:
    context.configure(connection=connection)
    with context.begin_transaction():
        context.run_migrations()


async def run_migrations_online() -> None:
    section = config.get_section(config.config_ini_section, {})
    section["sqlalchemy.url"] = _database_url()
    engine = async_engine_from_config(section, prefix="sqlalchemy.", poolclass=pool.NullPool)
    async with engine.connect() as connection:
        await connection.run_sync(_do_run_migrations)
    await engine.dispose()


if context.is_offline_mode():
    run_migrations_offline()
else:
    asyncio.run(run_migrations_online())
