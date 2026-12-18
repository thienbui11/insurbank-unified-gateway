"""Đọc điều khoản từ `policy_chunks`, dùng chung cho bộ tra cứu từ vựng và vector."""

from collections.abc import Sequence
from typing import Any, Final

from sqlalchemy import select
from sqlalchemy.engine import Row
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.domain.policy.clause import Clause
from insurbank_ai.infrastructure.vectorstore.clause_table import policy_chunks as _t

CLAUSE_COLUMNS: Final = (
    _t.c.product,
    _t.c.product_version,
    _t.c.clause_id,
    _t.c.title,
    _t.c.content,
    _t.c.effective_from,
)


def to_clause(row: Row[*tuple[Any, ...]]) -> Clause:
    return Clause(
        product=row.product,
        product_version=row.product_version,
        clause_id=row.clause_id,
        title=row.title,
        text=row.content,
        effective_from=row.effective_from,
    )


async def fetch_clauses(engine: AsyncEngine, product_version: str, clause_ids: Sequence[str]) -> list[Clause]:
    """Đúng các điều khoản được hỏi của `product_version`, theo thứ tự hỏi; mã không có thì bỏ qua."""
    if not clause_ids:
        return []
    async with engine.connect() as conn:
        rows = (
            await conn.execute(
                select(*CLAUSE_COLUMNS).where(
                    _t.c.product_version == product_version, _t.c.clause_id.in_(list(clause_ids))
                )
            )
        ).all()
    by_code = {row.clause_id: to_clause(row) for row in rows}
    return [by_code[code] for code in dict.fromkeys(clause_ids) if code in by_code]
