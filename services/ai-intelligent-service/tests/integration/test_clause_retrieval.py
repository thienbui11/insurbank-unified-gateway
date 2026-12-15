"""Kho điều khoản và tra cứu từ vựng trên PostgreSQL thật (thiết kế tuần 7, mục 5.4-5.5).

Migrate từ DB trống, nạp hai file quy tắc thật, rồi kiểm tra tra cứu theo mã, theo từ khóa không dấu,
lọc phiên bản, nạp lại không đổi và nạp nội dung khác cùng mã. Test là hàm đồng bộ như các test tích hợp
khác (Alembic tự gọi `asyncio.run`).
"""

import asyncio
import uuid
from collections.abc import Awaitable, Callable
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

import pytest
from alembic import command
from alembic.config import Config
from sqlalchemy import text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.application.policy.ingest_clauses import IngestClauses
from insurbank_ai.application.ports.clauses import ClauseConflictError, RetrievalMethod, SaveResult
from insurbank_ai.infrastructure.persistence.db import create_db_engine
from insurbank_ai.infrastructure.system import UuidV7Generator
from insurbank_ai.infrastructure.vectorstore.clause_store import PostgresClauseStore
from insurbank_ai.infrastructure.vectorstore.lexical_retriever import PostgresLexicalClauseRetriever

pytestmark = pytest.mark.integration

RULES_DIR = Path(__file__).resolve().parents[4] / "mock-data" / "policy-rules"
OLD_RULES = Path(__file__).parent / "data" / "SK-2025.1.md"
SK = "SK-2026.1"
XE = "XE-2026.1"
NOW = datetime(2026, 12, 15, 8, 0, tzinfo=UTC)


class _Clock:
    def now(self) -> datetime:
        return NOW


def _read(path: Path) -> str:
    return path.read_text(encoding="utf-8")


def _real_rules() -> dict[str, str]:
    return {p.name: _read(p) for p in sorted(RULES_DIR.glob("*.md"))}


def _run[T](pg_url: str, work: Callable[[AsyncEngine], Awaitable[T]]) -> T:
    async def go() -> T:
        engine = create_db_engine(pg_url)
        try:
            return await work(engine)
        finally:
            await engine.dispose()

    return asyncio.run(go())


def _ingest(pg_url: str, documents: dict[str, str]) -> SaveResult:
    async def work(engine: AsyncEngine) -> SaveResult:
        store = PostgresClauseStore(engine, _Clock(), UuidV7Generator(_Clock()))
        return await IngestClauses(store).execute(documents)

    return _run(pg_url, work)


def _retrieve(pg_url: str, version: str, query: str, limit: int = 5) -> list[tuple[str, RetrievalMethod]]:
    async def work(engine: AsyncEngine) -> list[tuple[str, RetrievalMethod]]:
        found = await PostgresLexicalClauseRetriever(engine).retrieve(version, query, limit)
        return [(r.clause.clause_id, r.method) for r in found]

    return _run(pg_url, work)


def _sql(pg_url: str, sql: str, params: dict[str, Any] | None = None) -> list[Any]:
    async def work(engine: AsyncEngine) -> list[Any]:
        async with engine.begin() as conn:
            result = await conn.execute(text(sql), params or {})
            return list(result.all()) if result.returns_rows else []

    return _run(pg_url, work)


@pytest.fixture
def loaded(alembic_config: Config, pg_url: str) -> str:
    command.upgrade(alembic_config, "head")
    result = _ingest(pg_url, _real_rules())
    assert result == SaveResult(inserted=18, unchanged=0)
    return pg_url


def test_migration_creates_table_indexes_and_generated_vector(alembic_config: Config, pg_url: str) -> None:
    command.upgrade(alembic_config, "head")

    constraints = {
        r[0]
        for r in _sql(pg_url, "SELECT conname FROM pg_constraint WHERE conrelid = 'policy_chunks'::regclass")
    }
    assert {
        "uq_policy_chunks_version_clause",
        "ck_policy_chunks_clause_id",
        "ck_policy_chunks_content_hash",
        "ck_policy_chunks_prefix_matches_version",
        "ck_policy_chunks_not_empty",
    } <= constraints
    index_defs = [
        r[0] for r in _sql(pg_url, "SELECT indexdef FROM pg_indexes WHERE tablename = 'policy_chunks'")
    ]
    assert any("USING gin (search_vector)" in d for d in index_defs)
    generated = _sql(
        pg_url,
        "SELECT is_generated FROM information_schema.columns "
        "WHERE table_name = 'policy_chunks' AND column_name = 'search_vector'",
    )
    assert generated == [("ALWAYS",)]


def test_checks_reject_malformed_rows(alembic_config: Config, pg_url: str) -> None:
    command.upgrade(alembic_config, "head")
    insert = (
        "INSERT INTO policy_chunks (id, product, product_version, clause_id, title, content, content_hash, "
        "search_text, effective_from, created_at) VALUES (:id, 'P', :v, :c, 't', 'x', :h, 'x', "
        "'2026-01-01', now())"
    )
    ok = {"v": SK, "c": "SK-1.1", "h": "a" * 64}

    def row(**override: str) -> dict[str, Any]:
        return {"id": uuid.uuid4(), **ok, **override}

    _sql(pg_url, insert, row())
    with pytest.raises(IntegrityError, match="uq_policy_chunks_version_clause"):
        _sql(pg_url, insert, row(h="b" * 64))
    with pytest.raises(IntegrityError, match="ck_policy_chunks_clause_id"):
        _sql(pg_url, insert, row(c="SK5.1"))
    with pytest.raises(IntegrityError, match="ck_policy_chunks_content_hash"):
        _sql(pg_url, insert, row(c="SK-1.2", h="XYZ"))
    with pytest.raises(IntegrityError, match="ck_policy_chunks_prefix_matches_version"):
        _sql(pg_url, insert, row(c="XE-1.1"))


def test_exact_clause_code_is_found_first(loaded: str) -> None:
    found = _retrieve(loaded, SK, "cho tôi xem điều khoản SK-4.2")

    assert found[0] == ("SK-4.2", RetrievalMethod.EXACT)
    assert [cid for cid, _ in found].count("SK-4.2") == 1


def test_unaccented_query_finds_supplement_exclusion(loaded: str) -> None:
    found = _retrieve(loaded, SK, "thuc pham chuc nang co duoc boi thuong khong")

    assert found[0] == ("SK-5.1", RetrievalMethod.FULL_TEXT)


def test_accented_and_unaccented_queries_agree(loaded: str) -> None:
    accented = _retrieve(loaded, SK, "Điều trị thẩm mỹ có được bồi thường không?")
    plain = _retrieve(loaded, SK, "dieu tri tham my co duoc boi thuong khong")

    assert accented == plain
    assert accented[0][0] == "SK-5.2"


def test_other_product_version_never_returns_foreign_clauses(loaded: str) -> None:
    sk_only_question = "vitamin kem duong da"

    assert _retrieve(loaded, XE, sk_only_question) == []
    assert _retrieve(loaded, XE, "SK-5.1") == []
    assert _retrieve(loaded, "SK-1999.1", sk_only_question) == []
    for cid, _ in _retrieve(loaded, XE, "khau tru nong do con giay phep xe"):
        assert cid.startswith("XE-")


def test_version_trap_between_two_versions_of_same_product(loaded: str) -> None:
    result = _ingest(loaded, {"SK-2025.1.md": _read(OLD_RULES)})
    assert result == SaveResult(inserted=2, unchanged=0)
    question = "Hạn mức nội trú tối đa mỗi năm là bao nhiêu"

    new = _retrieve(loaded, SK, question)
    old = _retrieve(loaded, "SK-2025.1", question)

    assert new[0][0] == "SK-4.1" and old[0][0] == "SK-4.1"
    texts = _sql(loaded, "SELECT product_version, content FROM policy_chunks WHERE clause_id = 'SK-4.1'")
    assert {v: ("100.000.000" in c) for v, c in texts} == {SK: True, "SK-2025.1": False}
    # Điều khoản chỉ có ở bản cũ (thai sản) không lọt sang bản mới.
    assert _retrieve(loaded, "SK-2025.1", "quyen loi thai")[0][0] == "SK-4.4"
    assert _retrieve(loaded, SK, "quyen loi thai") == []
    assert _retrieve(loaded, SK, "SK-4.4") == []


def test_reingesting_same_files_changes_nothing(loaded: str) -> None:
    before = _sql(loaded, "SELECT id, created_at FROM policy_chunks ORDER BY clause_id")

    result = _ingest(loaded, _real_rules())

    assert result == SaveResult(inserted=0, unchanged=18)
    assert _sql(loaded, "SELECT id, created_at FROM policy_chunks ORDER BY clause_id") == before


def test_changed_content_for_existing_code_raises_and_writes_nothing(loaded: str) -> None:
    sk = _read(RULES_DIR / "SK-2026.1.md")
    tampered = sk.replace("Mỗi hóa đơn chỉ được bồi thường một lần.", "Mỗi hóa đơn được bồi thường hai lần.")
    assert tampered != sk
    # Một điều khoản mới cùng lô: lô bị từ chối trọn vẹn nên điều khoản mới cũng không được ghi.
    extra = tampered + "\n### SK-9.9 Điều khoản thêm\n\nNội dung thêm.\n"

    with pytest.raises(ClauseConflictError, match=r"SK-6\.2"):
        _ingest(loaded, {"SK-2026.1.md": extra})

    assert _sql(loaded, "SELECT count(*) FROM policy_chunks") == [(18,)]
    stored = _sql(loaded, "SELECT content FROM policy_chunks WHERE clause_id = 'SK-6.2'")
    assert "một lần" in stored[0][0]


def test_query_with_sql_and_tsquery_syntax_is_inert(loaded: str) -> None:
    hostile = "'; DROP TABLE policy_chunks; -- | & ! ( ) <-> :* nội trú"

    found = _retrieve(loaded, SK, hostile)

    assert found
    assert _sql(loaded, "SELECT count(*) FROM policy_chunks") == [(18,)]


def _fetch(pg_url: str, version: str, clause_ids: list[str]) -> list[str]:
    async def work(engine: AsyncEngine) -> list[str]:
        found = await PostgresLexicalClauseRetriever(engine).fetch(version, clause_ids)
        return [c.clause_id for c in found]

    return _run(pg_url, work)


def test_fetch_returns_requested_clauses_of_that_version_in_request_order(loaded: str) -> None:
    assert _fetch(loaded, SK, ["SK-5.3", "SK-5.1", "SK-5.2"]) == ["SK-5.3", "SK-5.1", "SK-5.2"]
    assert _fetch(loaded, SK, ["XE-5.4", "SK-9.9"]) == []
    assert _fetch(loaded, XE, ["XE-5.4"]) == ["XE-5.4"]
    assert _fetch(loaded, SK, []) == []


def test_limit_and_dedup(loaded: str) -> None:
    found = _retrieve(loaded, SK, "SK-4.1 hạn mức nội trú bồi thường", limit=3)

    assert len(found) <= 3
    ids = [cid for cid, _ in found]
    assert len(ids) == len(set(ids))
    assert ids[0] == "SK-4.1"
    assert _retrieve(loaded, SK, "noi tru", limit=0) == []
