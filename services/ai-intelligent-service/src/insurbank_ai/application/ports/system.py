"""Port hệ thống: đồng hồ và bộ sinh id, inject để test điều khiển được thời gian và id."""

from datetime import datetime
from typing import Protocol
from uuid import UUID


class Clock(Protocol):
    def now(self) -> datetime:
        """Thời điểm hiện tại, UTC, có tzinfo."""
        ...


class IdGenerator(Protocol):
    def new_id(self) -> UUID:
        """UUIDv7 (RFC 9562): tăng theo thời gian, dùng làm khóa chính sinh ở ứng dụng."""
        ...
