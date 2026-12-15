"""Kho điều khoản trên PostgreSQL: nạp bất biến theo phiên bản (thiết kế tuần 7, mục 5.3).

`INSERT ... ON CONFLICT (product_version, clause_id) DO NOTHING RETURNING id` rồi so hash: không có
khe hở "đọc trước rồi chèn" khi hai tiến trình nạp cùng lúc, và unique constraint là hàng rào cuối.
Toàn bộ lô trong một transaction: một điều khoản xung đột thì không điều khoản nào được ghi.
"""

from collections.abc import Sequence

from sqlalchemy import select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.application.ports.clauses import ClauseConflictError, SaveResult
from insurbank_ai.application.ports.system import Clock, IdGenerator
from insurbank_ai.domain.policy.clause import Clause
from insurbank_ai.infrastructure.vectorstore.clause_table import policy_chunks as _t


class PostgresClauseStore:
    def __init__(self, engine: AsyncEngine, clock: Clock, ids: IdGenerator) -> None:
        self._engine = engine
        self._clock = clock
        self._ids = ids

    async def save_all(self, clauses: Sequence[Clause]) -> SaveResult:
        inserted = 0
        unchanged = 0
        async with self._engine.begin() as conn:
            for clause in clauses:
                stmt = (
                    insert(_t)
                    .values(
                        id=self._ids.new_id(),
                        product=clause.product,
                        product_version=clause.product_version,
                        clause_id=clause.clause_id,
                        title=clause.title,
                        content=clause.text,
                        content_hash=clause.content_hash,
                        search_text=clause.search_text,
                        effective_from=clause.effective_from,
                        created_at=self._clock.now(),
                    )
                    .on_conflict_do_nothing(constraint="uq_policy_chunks_version_clause")
                    .returning(_t.c.id)
                )
                if (await conn.execute(stmt)).first() is not None:
                    inserted += 1
                    continue
                existing = (
                    await conn.execute(
                        select(_t.c.content_hash).where(
                            _t.c.product_version == clause.product_version,
                            _t.c.clause_id == clause.clause_id,
                        )
                    )
                ).scalar_one()
                if existing != clause.content_hash:
                    raise ClauseConflictError(clause.product_version, clause.clause_id)
                unchanged += 1
        return SaveResult(inserted=inserted, unchanged=unchanged)
