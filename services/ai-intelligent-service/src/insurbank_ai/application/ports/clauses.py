"""Port kho điều khoản và tra cứu điều khoản (thiết kế tuần 7, mục 5.3-5.4).

Hai port tách nhau: nạp (ghi, bất biến theo phiên bản) và tra cứu (đọc, có xếp hạng). Tuần 8 thêm
tra cứu vector và tra cứu lai sau cùng `ClauseRetrieverPort` mà không đụng phía nạp.
"""

from collections.abc import Sequence
from dataclasses import dataclass
from enum import StrEnum
from typing import Protocol

from insurbank_ai.domain.policy.clause import Clause


class RetrievalMethod(StrEnum):
    """Cách một điều khoản được tìm thấy; chỉ để ghi nhận và gỡ lỗi, không đổi cách dùng kết quả."""

    EXACT = "EXACT"
    FULL_TEXT = "FULL_TEXT"
    VECTOR = "VECTOR"
    HYBRID = "HYBRID"


@dataclass(frozen=True)
class RetrievedClause:
    clause: Clause
    score: float
    method: RetrievalMethod


class ClauseConflictError(Exception):
    """Cùng (product_version, clause_id) nhưng khác nội dung: đổi nội dung phải ra phiên bản mới."""

    def __init__(self, product_version: str, clause_id: str) -> None:
        super().__init__(
            f"Điều khoản {clause_id} của {product_version} đã tồn tại với nội dung khác; "
            "đổi nội dung phải ra phiên bản quy tắc mới"
        )
        self.product_version = product_version
        self.clause_id = clause_id


@dataclass(frozen=True)
class SaveResult:
    inserted: int
    unchanged: int


class ClauseStorePort(Protocol):
    async def save_all(self, clauses: Sequence[Clause]) -> SaveResult:
        """Lưu tất cả hoặc không gì cả (một transaction).

        Cùng hash đã có thì bỏ qua (`unchanged`); khác hash thì `ClauseConflictError`, không ghi gì.
        """
        ...


class ClauseRetrieverPort(Protocol):
    async def retrieve(self, product_version: str, query: str, limit: int = 5) -> list[RetrievedClause]:
        """Điều khoản của đúng `product_version` (lọc cứng), xếp theo độ liên quan, tối đa `limit`."""
        ...

    async def fetch(self, product_version: str, clause_ids: Sequence[str]) -> list[Clause]:
        """Đúng các điều khoản được hỏi của `product_version`, theo thứ tự hỏi; mã không có thì bỏ qua.

        Dùng khi danh sách đóng phải hiện đủ cho LLM (điều khoản loại trừ), không qua xếp hạng.
        """
        ...
