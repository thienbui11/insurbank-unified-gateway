"""Tra cứu điều khoản lai: từ vựng + vector, trộn bằng Reciprocal Rank Fusion (thiết kế tuần 8, mục 13).

- Mã điều khoản khớp nguyên văn (`EXACT`, từ bộ tra cứu từ vựng) luôn đứng đầu như tuần 7: người dùng
  gõ "SK-4.2" thì muốn đúng SK-4.2, không phải điều khoản "gần nghĩa nhất".
- Phần còn lại: mỗi bên lấy tối đa `candidates` ứng viên, trộn bằng RRF `Σ 1/(k + hạng)`, k = 60.
  RRF chỉ dùng hạng nên không phải chuẩn hóa hai thang điểm khác nhau (`ts_rank_cd` không có trần,
  cosine trong [0, 2]).
- Nhánh vector lỗi (`EmbeddingUnavailableError`: Ollama tắt, model chưa kéo về) thì trả kết quả từ vựng
  và log cảnh báo: mất model embedding làm truy xuất kém đi chứ không làm hỏng thẩm định.
- Lọc `product_version` là việc của từng bên (đều lọc cứng trong `WHERE`), nên kết quả trộn cũng không
  bao giờ chứa điều khoản của phiên bản khác.
"""

import logging
from collections.abc import Sequence
from typing import Final

from insurbank_ai.application.ports.clauses import ClauseRetrieverPort, RetrievalMethod, RetrievedClause
from insurbank_ai.application.ports.embeddings import EmbeddingUnavailableError
from insurbank_ai.domain.policy.clause import Clause

_logger = logging.getLogger(__name__)

RRF_K: Final = 60
"""Hằng số của bài báo gốc (Cormack và cộng sự, 2009); chọn trước khi đo, không tinh chỉnh theo kết quả."""

CANDIDATES: Final = 20
"""Số ứng viên mỗi bên đưa vào trộn: lớn hơn số điều khoản của một phiên bản (tối đa 10), nên với
corpus hiện tại mỗi bên đưa vào toàn bộ những gì nó tìm thấy."""


def rrf_fuse(rankings: Sequence[Sequence[str]], k: int = RRF_K) -> list[tuple[str, float]]:
    """Trộn các danh sách xếp hạng thành một, điểm giảm dần.

    Một mục lặp lại trong cùng danh sách chỉ tính một lần, ở hạng tốt nhất. Điểm bằng nhau thì mục có
    hạng đơn lẻ tốt hơn đứng trước, rồi tới mục thuộc danh sách đứng trước (từ vựng trước vector), để
    thứ tự xác định và không phụ thuộc thứ tự duyệt dict.
    """
    if k < 0:
        raise ValueError("k phải không âm")
    scores: dict[str, float] = {}
    best: dict[str, tuple[int, int]] = {}  # mã → (hạng tốt nhất, chỉ số danh sách có hạng đó)
    for list_index, ranking in enumerate(rankings):
        counted: set[str] = set()
        for rank, item in enumerate(ranking, start=1):
            if item in counted:
                continue
            counted.add(item)
            scores[item] = scores.get(item, 0.0) + 1 / (k + rank)
            if item not in best or (rank, list_index) < best[item]:
                best[item] = (rank, list_index)
    ordered = sorted(scores, key=lambda item: (-scores[item], best[item], item))
    return [(item, scores[item]) for item in ordered]


class HybridClauseRetriever:
    def __init__(
        self,
        lexical: ClauseRetrieverPort,
        vector: ClauseRetrieverPort,
        *,
        k: int = RRF_K,
        candidates: int = CANDIDATES,
    ) -> None:
        self._lexical = lexical
        self._vector = vector
        self._k = k
        self._candidates = candidates

    async def fetch(self, product_version: str, clause_ids: Sequence[str]) -> list[Clause]:
        return await self._lexical.fetch(product_version, clause_ids)

    async def retrieve(self, product_version: str, query: str, limit: int = 5) -> list[RetrievedClause]:
        if limit <= 0:
            return []
        pool = max(self._candidates, limit)
        lexical = await self._lexical.retrieve(product_version, query, pool)
        try:
            vector = await self._vector.retrieve(product_version, query, pool)
        except EmbeddingUnavailableError as exc:
            _logger.warning("Không có embedding (%s): tra cứu điều khoản chỉ bằng từ vựng", exc.reason)
            return lexical[:limit]

        exact = [r for r in lexical if r.method is RetrievalMethod.EXACT]
        pinned = {r.clause.clause_id for r in exact}
        clauses = {r.clause.clause_id: r.clause for r in (*lexical, *vector)}
        fused = rrf_fuse(
            [
                [r.clause.clause_id for r in lexical if r.clause.clause_id not in pinned],
                [r.clause.clause_id for r in vector if r.clause.clause_id not in pinned],
            ],
            self._k,
        )
        merged = [RetrievedClause(clauses[code], score, RetrievalMethod.HYBRID) for code, score in fused]
        return [*exact, *merged][:limit]
