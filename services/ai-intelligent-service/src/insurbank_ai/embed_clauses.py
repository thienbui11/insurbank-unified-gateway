"""CLI tính vector cho điều khoản chưa có vector của model đang cấu hình (thiết kế tuần 8, mục 13).

    uv run python -m insurbank_ai.embed_clauses

Chạy sau `ingest_clauses`. Dùng `DATABASE_URL`, `OLLAMA_BASE_URL`, `OLLAMA_EMBED_MODEL` (mặc định
`bge-m3`, kéo trước bằng `ollama pull bge-m3`). Chạy lại chỉ tính phần còn thiếu. Văn bản điều khoản
không rời máy: chỉ gọi Ollama local.
"""

import argparse
import asyncio
import io
import os
import sys

import httpx

from insurbank_ai.application.policy.embed_clauses import EmbedClauses, EmbedResult
from insurbank_ai.application.ports.embeddings import EmbeddingPort, EmbeddingUnavailableError
from insurbank_ai.core.config import get_settings
from insurbank_ai.infrastructure.persistence.db import create_db_engine
from insurbank_ai.infrastructure.system import SystemClock
from insurbank_ai.infrastructure.vectorstore.embedding_store import PostgresClauseEmbeddingStore
from insurbank_ai.infrastructure.vectorstore.factory import build_embedder


async def embed(database_url: str, embedder: EmbeddingPort) -> EmbedResult:
    engine = create_db_engine(database_url)
    try:
        return await EmbedClauses(PostgresClauseEmbeddingStore(engine, SystemClock()), embedder).execute()
    finally:
        await engine.dispose()


async def _embed_with_ollama(database_url: str) -> EmbedResult:
    settings = get_settings()
    async with httpx.AsyncClient(base_url=settings.ollama_base_url) as client:
        return await embed(database_url, build_embedder(settings, client, batch=True))


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(prog="embed_clauses", description="Tính vector cho điều khoản")
    parser.parse_args(argv)
    for stream in (sys.stdout, sys.stderr):  # console Windows mặc định cp1252, không in được tiếng Việt
        if isinstance(stream, io.TextIOWrapper):
            stream.reconfigure(encoding="utf-8", errors="replace")
    get_settings.cache_clear()  # đọc biến môi trường của lần chạy này
    url = os.environ.get("DATABASE_URL") or get_settings().database_url
    try:
        result = asyncio.run(_embed_with_ollama(url))
    except EmbeddingUnavailableError as exc:
        print(
            f"Lỗi: không tính được vector ({exc}). Kiểm Ollama đang chạy và đã "
            f"`ollama pull {get_settings().ollama_embed_model}`; các lô đã xong vẫn được giữ.",
            file=sys.stderr,
        )
        return 1
    print(f"Đã tính vector cho {result.embedded} điều khoản, {result.skipped} đã có từ lần chạy khác.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
