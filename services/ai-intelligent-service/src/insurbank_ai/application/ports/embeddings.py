"""Port tính embedding văn bản (thiết kế tuần 8, mục 13).

Chỉ chạy model local (Ollama): câu hỏi lúc thẩm định là mô tả dòng hóa đơn, không gửi ra ngoài để lấy
vector. Vector lưu kèm tên model, nên đổi model là một bộ vector mới, không trộn với bộ cũ.
"""

from collections.abc import Sequence
from dataclasses import dataclass
from typing import Protocol
from uuid import UUID

Vector = tuple[float, ...]


class EmbeddingUnavailableError(Exception):
    """Không có vector dùng được (mất kết nối, hết giờ, model chưa kéo về, đầu ra sai hình dạng).

    Bên tra cứu lai coi lỗi này là "không có nhánh vector" và trả kết quả từ vựng; bên nạp dừng lại.
    `reason` là giá trị của `UnavailableReason` hoặc `BAD_OUTPUT`; thông điệp không chứa văn bản đầu vào.
    """

    def __init__(self, reason: str, detail: str) -> None:
        super().__init__(f"{reason}: {detail}")
        self.reason = reason


class EmbeddingPort(Protocol):
    @property
    def model(self) -> str:
        """Tên model, lưu cùng vector để chỉ so vector của cùng một model."""
        ...

    async def embed(self, texts: Sequence[str]) -> list[Vector]:
        """Một vector cho mỗi văn bản, cùng thứ tự; mọi vector cùng số chiều của model."""
        ...


@dataclass(frozen=True)
class PendingClause:
    """Điều khoản chưa có vector của một model. `chunk_id` là khóa của dòng điều khoản đã lưu."""

    chunk_id: UUID
    title: str
    text: str


class ClauseEmbeddingStorePort(Protocol):
    async def pending(self, model: str) -> list[PendingClause]:
        """Mọi điều khoản (mọi phiên bản) chưa có vector của `model`, thứ tự ổn định."""
        ...

    async def save(self, model: str, vectors: Sequence[tuple[UUID, Vector]]) -> int:
        """Lưu một lô trong một transaction; dòng đã có (tiến trình khác vừa ghi) thì bỏ qua.

        Trả số dòng thực sự được thêm.
        """
        ...
