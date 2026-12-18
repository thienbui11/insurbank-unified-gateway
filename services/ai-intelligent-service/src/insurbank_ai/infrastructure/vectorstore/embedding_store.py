"""Kho vector điều khoản trên PostgreSQL + pgvector (thiết kế tuần 8, mục 13).

Mỗi lô là một `INSERT ... ON CONFLICT DO NOTHING RETURNING` trong một transaction ngắn: hai tiến trình
tính vector cùng lúc thì một bên ghi, bên kia bỏ qua, không có khe "đọc rồi chèn".
"""

from collections.abc import Sequence
from uuid import UUID

from sqlalchemy import exists, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.application.ports.embeddings import PendingClause, Vector
from insurbank_ai.application.ports.system import Clock
from insurbank_ai.infrastructure.vectorstore.clause_table import clause_embeddings as _e
from insurbank_ai.infrastructure.vectorstore.clause_table import policy_chunks as _t


class PostgresClauseEmbeddingStore:
    def __init__(self, engine: AsyncEngine, clock: Clock) -> None:
        self._engine = engine
        self._clock = clock

    async def pending(self, model: str) -> list[PendingClause]:
        has_vector = exists().where(_e.c.chunk_id == _t.c.id, _e.c.model == model)
        stmt = (
            select(_t.c.id, _t.c.title, _t.c.content)
            .where(~has_vector)
            .order_by(_t.c.product_version, _t.c.clause_id)
        )
        async with self._engine.connect() as conn:
            rows = (await conn.execute(stmt)).all()
        return [PendingClause(chunk_id=row.id, title=row.title, text=row.content) for row in rows]

    async def save(self, model: str, vectors: Sequence[tuple[UUID, Vector]]) -> int:
        if not vectors:
            return 0
        now = self._clock.now()
        stmt = (
            insert(_e)
            .values(
                [
                    # Kiểu VECTOR của pgvector nhận list, không nhận tuple.
                    {"chunk_id": chunk_id, "model": model, "embedding": list(vector), "created_at": now}
                    for chunk_id, vector in vectors
                ]
            )
            .on_conflict_do_nothing(constraint="pk_clause_embeddings")
            .returning(_e.c.chunk_id)
        )
        async with self._engine.begin() as conn:
            return len((await conn.execute(stmt)).all())
