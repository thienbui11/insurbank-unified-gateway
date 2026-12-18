"""Use case tính vector cho điều khoản chưa có vector của model đang cấu hình (thiết kế tuần 8, mục 13).

Gọi model theo lô và **ngoài** transaction; mỗi lô lưu trong một transaction ngắn. Model lỗi giữa
chừng thì dừng, các lô trước vẫn còn, chạy lại chỉ tính phần thiếu. Điều khoản bất biến theo phiên bản
nên vector đã lưu không bao giờ cũ; đổi model là một bộ vector mới.
"""

from dataclasses import dataclass
from typing import Final

from insurbank_ai.application.ports.embeddings import ClauseEmbeddingStorePort, EmbeddingPort

BATCH_SIZE: Final = 16


def embedding_text(title: str, text: str) -> str:
    """Văn bản đem đi tính vector cho một điều khoản: tiêu đề rồi nội dung (câu hỏi thì giữ nguyên văn)."""
    return f"{title}\n{text}"


@dataclass(frozen=True)
class EmbedResult:
    embedded: int
    skipped: int
    """Dòng tiến trình khác đã ghi trong lúc chạy (không lỗi, chỉ không đếm là mới)."""


class EmbedClauses:
    def __init__(
        self, store: ClauseEmbeddingStorePort, embedder: EmbeddingPort, *, batch_size: int = BATCH_SIZE
    ) -> None:
        if batch_size <= 0:
            raise ValueError("batch_size phải dương")
        self._store = store
        self._embedder = embedder
        self._batch_size = batch_size

    async def execute(self) -> EmbedResult:
        """Raises:
        EmbeddingUnavailableError: model không trả được vector; các lô trước đã lưu.
        """
        model = self._embedder.model
        pending = await self._store.pending(model)
        embedded = 0
        for start in range(0, len(pending), self._batch_size):
            batch = pending[start : start + self._batch_size]
            vectors = await self._embedder.embed([embedding_text(p.title, p.text) for p in batch])
            embedded += await self._store.save(
                model, [(p.chunk_id, v) for p, v in zip(batch, vectors, strict=True)]
            )
        return EmbedResult(embedded=embedded, skipped=len(pending) - embedded)
