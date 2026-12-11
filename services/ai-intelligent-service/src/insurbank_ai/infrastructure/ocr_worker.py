"""Worker OCR chạy trong lifespan của FastAPI (thiết kế OCR, mục 5.7).

- `concurrency` tác vụ asyncio, mỗi tác vụ lặp `run_once()`; không có job thì nghỉ `idle_poll` giây.
  Nhiều bản service chạy song song vẫn đúng nhờ `FOR UPDATE SKIP LOCKED` ở repository, nên worker
  không cần khóa phân tán.
- Một tác vụ bảo trì: mỗi `expire_every` giây chuyển job hết lượt sang `FAILED`, mỗi `purge_every`
  giây dọn nội dung job đã kết thúc quá `retention`. Lỗi ở đây chỉ ghi log, vòng lặp vẫn chạy.
- Lỗi lọt khỏi `run_once` (vốn đã tự bắt lỗi) chỉ ghi loại lỗi, không ghi message: message có thể
  chứa nội dung hóa đơn hoặc tham số SQL.
- `stop()`: thôi nhận job mới, chờ job đang xử lý xong (không hủy giữa chừng, để kết quả đã đọc được
  ghi lại). Hạn giữ (lease) của repository là chốt an toàn nếu tiến trình bị giết trước khi xong.
"""

import asyncio
import contextlib
import logging
from collections.abc import Awaitable, Callable
from datetime import timedelta
from typing import Protocol

logger = logging.getLogger(__name__)


class JobProcessor(Protocol):
    async def run_once(self) -> bool:
        """Xử lý tối đa một job; `False` nếu không có job."""
        ...


class JobMaintenance(Protocol):
    async def expire_exhausted(self) -> int: ...

    async def purge(self, older_than: timedelta) -> int: ...


class OcrWorker:
    def __init__(
        self,
        process: JobProcessor,
        repo: JobMaintenance,
        concurrency: int,
        idle_poll: float = 2.0,
        *,
        retention: timedelta = timedelta(days=7),
        expire_every: float = 60.0,
        purge_every: float = 3600.0,
    ) -> None:
        if concurrency < 1:
            raise ValueError("concurrency phải >= 1")
        self._process = process
        self._repo = repo
        self._concurrency = concurrency
        self._idle_poll = idle_poll
        self._retention = retention
        self._expire_every = expire_every
        self._purge_every = purge_every
        self._stopping = asyncio.Event()
        self._tasks: list[asyncio.Task[None]] = []

    def start(self) -> None:
        if self._tasks:
            raise RuntimeError("worker đã chạy")
        self._stopping.clear()
        self._tasks = [
            asyncio.create_task(self._run_loop(), name=f"ocr-worker-{i}") for i in range(self._concurrency)
        ]
        self._tasks.append(asyncio.create_task(self._maintenance_loop(), name="ocr-maintenance"))
        logger.info("OCR worker chạy với %d tác vụ", self._concurrency)

    async def stop(self) -> None:
        """Thôi nhận job, chờ mọi tác vụ (gồm job đang xử lý) kết thúc."""
        self._stopping.set()
        tasks, self._tasks = self._tasks, []
        await asyncio.gather(*tasks, return_exceptions=True)
        logger.info("OCR worker đã dừng")

    async def _run_loop(self) -> None:
        while not self._stopping.is_set():
            try:
                worked = await self._process.run_once()
            except Exception as exc:  # vòng worker không được chết
                logger.error("Lỗi lọt khỏi xử lý job OCR (%s)", type(exc).__name__)
                worked = False
            if not worked:
                await self._pause(self._idle_poll)

    async def _maintenance_loop(self) -> None:
        loop = asyncio.get_running_loop()
        last_purge: float | None = None
        while not self._stopping.is_set():
            await self._guarded("expire_exhausted", self._repo.expire_exhausted)
            if last_purge is None or loop.time() - last_purge >= self._purge_every:
                last_purge = loop.time()
                await self._guarded("purge", lambda: self._repo.purge(self._retention))
            await self._pause(self._expire_every)

    @staticmethod
    async def _guarded(name: str, step: Callable[[], Awaitable[int]]) -> None:
        try:
            count = await step()
        except Exception as exc:  # DB lỗi: lần sau thử lại
            logger.error("Bước bảo trì OCR %s lỗi (%s)", name, type(exc).__name__)
            return
        if count:
            logger.info("Bảo trì OCR %s: %d job", name, count)

    async def _pause(self, seconds: float) -> None:
        """Nghỉ `seconds` giây, hoặc ít hơn nếu `stop()` được gọi."""
        with contextlib.suppress(TimeoutError):
            await asyncio.wait_for(self._stopping.wait(), timeout=seconds)
