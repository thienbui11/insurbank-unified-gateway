"""Tra cứu điều khoản bằng vector trên PostgreSQL + pgvector (thiết kế tuần 8, mục 13).

- `product_version` và `model` là bộ lọc cứng trong `WHERE`: không bao giờ trả điều khoản của phiên
  bản khác, và không so vector của hai model khác nhau.
- Xếp theo khoảng cách cosine (`<=>`), quét tuần tự (không chỉ mục ANN, xem migration 0004); `score`
  là độ tương đồng cosine = 1 - khoảng cách.
- Vector của câu hỏi tính **trước** khi mở kết nối DB: không giữ kết nối trong lúc chờ model.
- Khác tra cứu từ vựng, nhánh vector luôn trả về "gần nhất" kể cả khi không gì liên quan; bộ tra cứu
  lai dùng nó để xếp hạng, không để quyết định có điều khoản phù hợp hay không.
"""

from collections.abc import Sequence

from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.application.ports.clauses import RetrievalMethod, RetrievedClause
from insurbank_ai.application.ports.embeddings import EmbeddingPort
from insurbank_ai.domain.policy.clause import Clause
from insurbank_ai.infrastructure.vectorstore.clause_rows import CLAUSE_COLUMNS, fetch_clauses, to_clause
from insurbank_ai.infrastructure.vectorstore.clause_table import clause_embeddings as _e
from insurbank_ai.infrastructure.vectorstore.clause_table import policy_chunks as _t


class PostgresVectorClauseRetriever:
    def __init__(self, engine: AsyncEngine, embedder: EmbeddingPort) -> None:
        self._engine = engine
        self._embedder = embedder

    async def fetch(self, product_version: str, clause_ids: Sequence[str]) -> list[Clause]:
        return await fetch_clauses(self._engine, product_version, clause_ids)

    async def retrieve(self, product_version: str, query: str, limit: int = 5) -> list[RetrievedClause]:
        """Raises:
        EmbeddingUnavailableError: không tính được vector cho câu hỏi.
        """
        if limit <= 0 or not query.strip():
            return []
        [vector] = await self._embedder.embed([query])
        distance = _e.c.embedding.cosine_distance(list(vector)).label("distance")
        stmt = (
            select(*CLAUSE_COLUMNS, distance)
            .select_from(_t.join(_e, _e.c.chunk_id == _t.c.id))
            .where(_t.c.product_version == product_version, _e.c.model == self._embedder.model)
            .order_by(distance, _t.c.clause_id)
            .limit(limit)
        )
        async with self._engine.connect() as conn:
            rows = (await conn.execute(stmt)).all()
        return [
            RetrievedClause(to_clause(row), 1.0 - float(row.distance), RetrievalMethod.VECTOR) for row in rows
        ]
