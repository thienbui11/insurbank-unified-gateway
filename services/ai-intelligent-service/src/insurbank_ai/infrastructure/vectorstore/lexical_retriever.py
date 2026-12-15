"""Tra cứu điều khoản bằng từ vựng trên PostgreSQL (thiết kế tuần 7, mục 5.4).

1. `product_version` là bộ lọc cứng trong `WHERE` của mọi truy vấn: không câu hỏi nào trả điều
   khoản của phiên bản khác, dù nội dung khớp hơn.
2. Mã điều khoản trong câu hỏi (VD "SK-5.1") lấy trước, `EXACT`.
3. Full-text: câu hỏi qua `tokenize` (cùng hàm với phía nạp), bỏ âm tiết hư từ, nối OR, xếp theo
   `ts_rank_cd`. `tsquery` dựng bằng `to_tsquery('simple', array_to_string(:tokens, ' | '))` với mảng
   token là tham số bind; token chỉ gồm [a-z0-9] nên không mang được cú pháp tsquery, và không có
   chuỗi SQL nào được ghép từ câu hỏi.
"""

import re
from collections.abc import Sequence
from typing import Any, Final

from sqlalchemy import ARRAY, Text, bindparam, cast, func, literal, select
from sqlalchemy.dialects.postgresql import REGCONFIG
from sqlalchemy.engine import Row
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.application.ports.clauses import RetrievalMethod, RetrievedClause
from insurbank_ai.domain.policy.clause import Clause, extract_clause_codes, tokenize
from insurbank_ai.infrastructure.vectorstore.clause_table import policy_chunks as _t

STOP_SYLLABLES: Final = frozenset(
    {
        "co", "la", "va", "cua", "duoc", "khong", "cho", "voi", "nhung", "nay",
        "de", "khi", "neu", "thi", "bi", "se", "da", "can", "phai", "nhu",
        "the", "nao", "gi", "o", "trong", "ve", "mot", "cac", "toi", "hay",
    }
)  # fmt: skip
"""Âm tiết hư từ tiếng Việt (đã bỏ dấu). Danh sách nhỏ, chọn trước khi đo; không tinh chỉnh theo kết quả."""

_CODE_TEXT: Final = re.compile(r"\b(?:sk|xe)-\d+\.\d+\b", re.IGNORECASE)


def query_tokens(query: str) -> list[str]:
    """Token để dựng OR-tsquery: bỏ mã điều khoản (đã xử lý riêng) và hư từ, giữ thứ tự, không trùng."""
    without_codes = _CODE_TEXT.sub(" ", query)
    return list(dict.fromkeys(t for t in tokenize(without_codes) if t not in STOP_SYLLABLES))


def _to_clause(row: Row[*tuple[Any, ...]]) -> Clause:
    return Clause(
        product=row.product,
        product_version=row.product_version,
        clause_id=row.clause_id,
        title=row.title,
        text=row.content,
        effective_from=row.effective_from,
    )


_CLAUSE_COLUMNS: Final = (
    _t.c.product,
    _t.c.product_version,
    _t.c.clause_id,
    _t.c.title,
    _t.c.content,
    _t.c.effective_from,
)


class PostgresLexicalClauseRetriever:
    def __init__(self, engine: AsyncEngine) -> None:
        self._engine = engine

    async def fetch(self, product_version: str, clause_ids: Sequence[str]) -> list[Clause]:
        if not clause_ids:
            return []
        async with self._engine.connect() as conn:
            rows = (
                await conn.execute(
                    select(*_CLAUSE_COLUMNS).where(
                        _t.c.product_version == product_version, _t.c.clause_id.in_(list(clause_ids))
                    )
                )
            ).all()
        by_code = {row.clause_id: _to_clause(row) for row in rows}
        return [by_code[code] for code in dict.fromkeys(clause_ids) if code in by_code]

    async def retrieve(self, product_version: str, query: str, limit: int = 5) -> list[RetrievedClause]:
        if limit <= 0:
            return []
        results: list[RetrievedClause] = []
        seen: set[str] = set()
        codes = extract_clause_codes(query)
        tokens = query_tokens(query)
        async with self._engine.connect() as conn:
            if codes:
                rows = (
                    await conn.execute(
                        select(*_CLAUSE_COLUMNS).where(
                            _t.c.product_version == product_version, _t.c.clause_id.in_(codes)
                        )
                    )
                ).all()
                by_code = {row.clause_id: row for row in rows}
                for code in codes:  # giữ thứ tự xuất hiện trong câu hỏi
                    if code in by_code:
                        seen.add(code)
                        results.append(RetrievedClause(_to_clause(by_code[code]), 1.0, RetrievalMethod.EXACT))
            if tokens and len(results) < limit:
                tsquery = func.to_tsquery(
                    cast(literal("simple"), REGCONFIG),
                    func.array_to_string(bindparam("tokens", tokens, type_=ARRAY(Text)), literal(" | ")),
                ).label("q")
                query_cte = select(tsquery).cte("query")
                rank = func.ts_rank_cd(_t.c.search_vector, query_cte.c.q).label("score")
                stmt = (
                    select(*_CLAUSE_COLUMNS, rank)
                    .select_from(_t.join(query_cte, _t.c.search_vector.op("@@")(query_cte.c.q)))
                    .where(_t.c.product_version == product_version)
                    .order_by(rank.desc(), _t.c.clause_id)
                    # Dư thêm số điều khoản EXACT đã lấy để sau khi bỏ trùng vẫn đủ `limit`.
                    .limit(limit + len(seen))
                )
                for row in (await conn.execute(stmt)).all():
                    if row.clause_id in seen:
                        continue
                    seen.add(row.clause_id)
                    results.append(
                        RetrievedClause(_to_clause(row), float(row.score), RetrievalMethod.FULL_TEXT)
                    )
        return results[:limit]
