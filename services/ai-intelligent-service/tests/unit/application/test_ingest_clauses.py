"""Use case nạp điều khoản: kiểm tra mọi file trước khi ghi, báo lỗi kèm tên file."""

from collections.abc import Sequence

import pytest

from insurbank_ai.application.policy.ingest_clauses import IngestClauses
from insurbank_ai.application.ports.clauses import SaveResult
from insurbank_ai.domain.policy.clause import Clause, ClauseParseError

GOOD = "---\nproduct: P\nversion: SK-2026.1\neffective_from: 2026-01-01\n---\n### SK-1.1 A\n\nx\n"
BAD = "---\nproduct: P\nversion: SK-2026.1\neffective_from: 2026-01-01\n---\n### SK1.1 A\n\nx\n"


class _FakeStore:
    def __init__(self) -> None:
        self.saved: list[Clause] = []

    async def save_all(self, clauses: Sequence[Clause]) -> SaveResult:
        self.saved.extend(clauses)
        return SaveResult(inserted=len(clauses), unchanged=0)


async def test_saves_clauses_of_all_documents() -> None:
    store = _FakeStore()

    result = await IngestClauses(store).execute({"a.md": GOOD})

    assert result == SaveResult(inserted=1, unchanged=0)
    assert [c.clause_id for c in store.saved] == ["SK-1.1"]


async def test_writes_nothing_when_any_document_is_malformed() -> None:
    store = _FakeStore()

    with pytest.raises(ClauseParseError, match=r"bad\.md"):
        await IngestClauses(store).execute({"good.md": GOOD, "bad.md": BAD})

    assert store.saved == []
