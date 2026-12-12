"""UUIDv7 theo RFC 9562 và đồng hồ hệ thống."""

import uuid
from datetime import UTC, datetime, timedelta

from insurbank_ai.infrastructure.system import SystemClock, UuidV7Generator

_T0 = datetime(2026, 12, 11, 8, 0, 0, 123_000, tzinfo=UTC)
# Tính bằng số nguyên (timedelta), không qua float của timestamp().
_T0_MS = (_T0 - datetime(1970, 1, 1, tzinfo=UTC)) // timedelta(milliseconds=1)


class _StepClock:
    """Đồng hồ giả: mỗi lần gọi tiến thêm `step`."""

    def __init__(self, start: datetime, step: timedelta) -> None:
        self._next = start
        self._step = step

    def now(self) -> datetime:
        current = self._next
        self._next += self._step
        return current


def _unix_ms(value: uuid.UUID) -> int:
    return value.int >> 80


def test_uuid7_has_version_7_variant_and_time_order() -> None:
    generator = UuidV7Generator(_StepClock(_T0, timedelta(milliseconds=1)))

    ids = [generator.new_id() for _ in range(50)]

    assert all(i.version == 7 for i in ids)
    assert all(i.variant == uuid.RFC_4122 for i in ids)
    # 48 bit đầu là mili giây Unix của Clock: id sinh ở mili giây sau thì lớn hơn.
    assert _unix_ms(ids[0]) == _T0_MS
    assert [_unix_ms(i) for i in ids] == [_unix_ms(ids[0]) + n for n in range(50)]
    assert ids == sorted(ids)
    assert len(set(ids)) == 50


def test_uuid7_same_millisecond_ids_are_distinct() -> None:
    generator = UuidV7Generator(_StepClock(_T0, timedelta(0)))

    ids = {generator.new_id() for _ in range(1000)}

    assert len(ids) == 1000
    assert {_unix_ms(i) for i in ids} == {_T0_MS}


def test_uuid7_millisecond_is_floored_not_rounded() -> None:
    # 0,999 ms sau _T0 vẫn thuộc mili giây của _T0 (cắt, không làm tròn lên).
    generator = UuidV7Generator(_StepClock(_T0 + timedelta(microseconds=999), timedelta(0)))

    assert _unix_ms(generator.new_id()) == _T0_MS


def test_system_clock_is_utc_aware() -> None:
    now = SystemClock().now()

    assert now.tzinfo is not None
    assert now.utcoffset() == timedelta(0)
