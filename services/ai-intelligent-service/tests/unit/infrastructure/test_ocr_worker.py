"""OcrWorker với use case và repository giả: vòng lặp không chết, dừng êm, bảo trì định kỳ."""

import asyncio
import logging
from datetime import timedelta

import pytest

from insurbank_ai.core.config import Settings
from insurbank_ai.infrastructure.ocr_worker import OcrWorker
from insurbank_ai.main import OCR_BACKOFF, ocr_lease


class _Maintenance:
    def __init__(self, *, fail_first_expire: bool = False) -> None:
        self.fail_first_expire = fail_first_expire
        self.expire_calls = 0
        self.purges: list[timedelta] = []

    async def expire_exhausted(self) -> int:
        self.expire_calls += 1
        if self.fail_first_expire and self.expire_calls == 1:
            raise RuntimeError("SELECT ... secret params")
        return 0

    async def purge(self, older_than: timedelta) -> int:
        self.purges.append(older_than)
        return 0


class _FlakyProcess:
    """Lần đầu ném lỗi (mang nội dung nhạy cảm), các lần sau không có job."""

    def __init__(self) -> None:
        self.calls = 0
        self.third_call = asyncio.Event()

    async def run_once(self) -> bool:
        self.calls += 1
        if self.calls == 1:
            raise RuntimeError("Nguyễn Văn A 0123456789")
        if self.calls >= 3:
            self.third_call.set()
        return False


async def test_worker_survives_exception_in_process(caplog: pytest.LogCaptureFixture) -> None:
    process = _FlakyProcess()
    worker = OcrWorker(process, _Maintenance(), concurrency=1, idle_poll=0.01, expire_every=0.01)

    with caplog.at_level(logging.ERROR):
        worker.start()
        await asyncio.wait_for(process.third_call.wait(), timeout=2)
        await worker.stop()

    assert process.calls >= 3
    assert "RuntimeError" in caplog.text
    assert "Nguyễn" not in caplog.text  # chỉ ghi loại lỗi, không ghi message


class _SlowProcess:
    def __init__(self) -> None:
        self.calls = 0
        self.started = asyncio.Event()
        self.release = asyncio.Event()
        self.finished = False

    async def run_once(self) -> bool:
        self.calls += 1
        self.started.set()
        await self.release.wait()
        self.finished = True
        return True


async def test_stop_waits_for_in_flight_job() -> None:
    process = _SlowProcess()
    worker = OcrWorker(process, _Maintenance(), concurrency=1, idle_poll=0.01)
    worker.start()
    await asyncio.wait_for(process.started.wait(), timeout=2)

    stopping = asyncio.create_task(worker.stop())
    await asyncio.sleep(0.05)
    assert not stopping.done()  # job đang chạy chưa xong thì stop() chưa trả về

    process.release.set()
    await asyncio.wait_for(stopping, timeout=2)
    assert process.finished
    assert process.calls == 1  # sau stop() không nhận thêm job


async def test_runs_concurrency_loops() -> None:
    process = _SlowProcess()
    calls_seen = asyncio.Event()

    async def run_once() -> bool:
        process.calls += 1
        if process.calls == 3:
            calls_seen.set()
        await process.release.wait()
        return True

    process.run_once = run_once  # type: ignore[method-assign]
    worker = OcrWorker(process, _Maintenance(), concurrency=3, idle_poll=0.01)
    worker.start()
    await asyncio.wait_for(calls_seen.wait(), timeout=2)  # ba job xử lý đồng thời
    process.release.set()
    await worker.stop()


async def test_maintenance_expires_and_purges_and_survives_errors(caplog: pytest.LogCaptureFixture) -> None:
    maintenance = _Maintenance(fail_first_expire=True)
    worker = OcrWorker(
        _FlakyProcess(),
        maintenance,
        concurrency=1,
        idle_poll=0.01,
        retention=timedelta(days=7),
        expire_every=0.01,
        purge_every=3600,
    )
    with caplog.at_level(logging.ERROR):
        worker.start()
        for _ in range(200):
            if maintenance.expire_calls >= 3:
                break
            await asyncio.sleep(0.01)
        await worker.stop()

    assert maintenance.expire_calls >= 3  # lỗi lần đầu không làm dừng vòng bảo trì
    assert maintenance.purges == [timedelta(days=7)]  # dọn ngay khi khởi động, rồi mỗi giờ
    assert "secret params" not in caplog.text


def test_zero_concurrency_rejected() -> None:
    with pytest.raises(ValueError, match="concurrency"):
        OcrWorker(_FlakyProcess(), _Maintenance(), concurrency=0)


def test_lease_exceeds_combined_model_timeouts() -> None:
    settings = Settings(gemini_timeout_seconds=60, ollama_timeout_seconds=900)
    assert ocr_lease(settings) > timedelta(seconds=960)
    assert (timedelta(seconds=30), timedelta(seconds=120)) == OCR_BACKOFF
