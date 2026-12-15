"""CLI nạp điều khoản vào `policy_chunks`.

    uv run python -m insurbank_ai.ingest_clauses ../../mock-data/policy-rules

Dùng `DATABASE_URL` (hoặc cấu hình ứng dụng). Chạy `uv run alembic upgrade head` trước. Nạp lại cùng nội dung
là không làm gì; cùng mã điều khoản nhưng nội dung khác thì lỗi và không ghi gì (xem thiết kế tuần 7, 5.3).
"""

import argparse
import asyncio
import io
import os
import sys
from pathlib import Path

from insurbank_ai.application.policy.ingest_clauses import IngestClauses
from insurbank_ai.application.ports.clauses import ClauseConflictError
from insurbank_ai.core.config import get_settings
from insurbank_ai.domain.policy.clause import ClauseParseError
from insurbank_ai.infrastructure.persistence.db import create_db_engine
from insurbank_ai.infrastructure.system import SystemClock, UuidV7Generator
from insurbank_ai.infrastructure.vectorstore.clause_store import PostgresClauseStore


async def ingest(directory: Path, database_url: str) -> tuple[int, int]:
    """Nạp mọi `*.md` trong thư mục; trả (số điều khoản mới, số điều khoản không đổi)."""
    files = sorted(directory.glob("*.md"))
    if not files:
        raise FileNotFoundError(f"Không có file .md nào trong {directory}")
    documents = {f.name: f.read_text(encoding="utf-8") for f in files}
    engine = create_db_engine(database_url)
    try:
        clock = SystemClock()
        store = PostgresClauseStore(engine, clock, UuidV7Generator(clock))
        result = await IngestClauses(store).execute(documents)
    finally:
        await engine.dispose()
    return result.inserted, result.unchanged


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="ingest_clauses", description="Nạp điều khoản quy tắc bảo hiểm")
    parser.add_argument("directory", type=Path, help="Thư mục chứa các file quy tắc *.md")
    args = parser.parse_args(argv)
    for stream in (sys.stdout, sys.stderr):  # console Windows mặc định cp1252, không in được tiếng Việt
        if isinstance(stream, io.TextIOWrapper):
            stream.reconfigure(encoding="utf-8", errors="replace")
    url = os.environ.get("DATABASE_URL") or get_settings().database_url
    try:
        inserted, unchanged = asyncio.run(ingest(args.directory, url))
    except (ClauseParseError, ClauseConflictError, FileNotFoundError) as exc:
        print(f"Lỗi: {exc}", file=sys.stderr)
        return 1
    print(f"Đã nạp {inserted} điều khoản mới, {unchanged} không đổi.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
