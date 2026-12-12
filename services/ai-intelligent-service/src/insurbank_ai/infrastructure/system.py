"""Hiện thực port hệ thống: đồng hồ thật và UUIDv7.

Python 3.12 chưa có `uuid.uuid7` (có từ 3.14), nên tự dựng theo RFC 9562 mục 5.7, không thêm
dependency. Thời điểm lấy từ `Clock` được inject, để test điều khiển được thứ tự id.
"""

import os
from datetime import UTC, datetime, timedelta
from typing import Final
from uuid import UUID

from insurbank_ai.application.ports.system import Clock

_EPOCH: Final = datetime(1970, 1, 1, tzinfo=UTC)
_ONE_MS: Final = timedelta(milliseconds=1)
_VERSION_7: Final = 0x7
_VARIANT_RFC: Final = 0b10


class SystemClock:
    def now(self) -> datetime:
        return datetime.now(UTC)


class UuidV7Generator:
    """UUIDv7: 48 bit mili giây Unix | version 7 | 12 bit ngẫu nhiên | variant 10 | 62 bit ngẫu nhiên.

    Id sinh ở mili giây sau luôn lớn hơn (sắp xếp theo thời gian, B-tree chèn ở cuối). Trong cùng
    một mili giây, thứ tự là ngẫu nhiên: không cần đơn điệu tuyệt đối, vì thứ tự nghiệp vụ dùng
    `created_at`, còn id chỉ cần duy nhất (74 bit ngẫu nhiên từ `os.urandom`).
    """

    def __init__(self, clock: Clock) -> None:
        self._clock = clock

    def new_id(self) -> UUID:
        # Phép chia timedelta là số nguyên chính xác, không qua float của timestamp().
        unix_ms = (self._clock.now() - _EPOCH) // _ONE_MS
        rand = int.from_bytes(os.urandom(10))  # 80 bit, dùng 74
        rand_a = rand >> 68  # 12 bit
        rand_b = rand & ((1 << 62) - 1)  # 62 bit
        value = (
            (unix_ms & ((1 << 48) - 1)) << 80 | _VERSION_7 << 76 | rand_a << 64 | _VARIANT_RFC << 62 | rand_b
        )
        return UUID(int=value)
