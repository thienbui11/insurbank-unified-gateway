"""Kiểm tra model Ollama trước khi dùng, dùng chung cho adapter vision và chat (ADR-0016).

Từ chối model có khả năng `thinking` (làm chậm, tốn token, có thể cắt cụt JSON) và model sai digest đã
ghim (kết quả không tái lập được): cả hai là `OllamaModelRejected`, service không được khởi động.

Ollama chưa chạy hoặc chưa kéo model không phải lỗi vĩnh viễn: `ensure_ready` tự kiểm lại tối đa mỗi
`READINESS_RECHECK_SECONDS` một lần (đồng hồ đơn điệu inject được), nên không phải khởi động lại service
sau khi `ollama pull`.
"""

import logging
import time
from collections.abc import Callable
from typing import Any, Final

import httpx

_logger = logging.getLogger(__name__)

_DIGEST_PREFIX: Final = "sha256:"
READINESS_RECHECK_SECONDS: Final = 30.0
"""Khoảng cách tối thiểu giữa hai lần kiểm lại model khi chưa sẵn sàng: không dội `/api/show` mỗi job."""


class OllamaModelRejected(RuntimeError):  # noqa: N818 - tên theo thiết kế OCR Task 4
    """Model thinking hoặc sai digest: không cho khởi động."""


def _normalize_digest(value: str) -> str:
    """Ollama trả digest trần (hex); cấu hình có thể kèm tiền tố `sha256:`."""
    return value.strip().lower().removeprefix(_DIGEST_PREFIX)


class OllamaModelGuard:
    def __init__(
        self,
        client: httpx.AsyncClient,
        *,
        model: str,
        digest: str | None,
        timeout: float,
        purpose: str,
        monotonic: Callable[[], float] = time.monotonic,
    ) -> None:
        self._client = client
        self._model = model
        self._pinned_digest = _normalize_digest(digest) if digest else None
        self._timeout = timeout
        self._purpose = purpose
        self._monotonic = monotonic
        self._ready = False
        self._actual_digest: str | None = None
        self._last_check: float | None = None

    @property
    def ready(self) -> bool:
        return self._ready

    @property
    def digest(self) -> str | None:
        """Digest đã tra được ở lần kiểm gần nhất, ghi vào kết quả để tái lập."""
        return self._actual_digest

    async def check(self) -> None:
        """Kiểm tra model.

        Raises:
            OllamaModelRejected: model có `thinking` trong `capabilities`, hoặc digest khác giá trị ghim.
        Model chưa kéo về hoặc Ollama không trả lời: không ném, chỉ đặt `ready = False`.
        """
        # Ghi mốc trước lệnh await đầu tiên: request chạy song song thấy mốc mới và không kiểm trùng.
        self._last_check = self._monotonic()
        self._ready = False
        self._actual_digest = None
        try:
            shown = await self._client.post("/api/show", json={"model": self._model}, timeout=self._timeout)
        except httpx.HTTPError as exc:
            _logger.warning("Ollama không trả lời khi kiểm tra model: %s", type(exc).__name__)
            return
        if shown.status_code != httpx.codes.OK:
            _logger.warning("Ollama chưa có model %s (HTTP %s)", self._model, shown.status_code)
            return
        # Chỉ tin `capabilities`: khóa `thinking` cấp cao nhất của /api/show không liên quan.
        capabilities = shown.json().get("capabilities") or []
        if "thinking" in capabilities:
            raise OllamaModelRejected(
                f"Model {self._model} có khả năng thinking, không dùng cho {self._purpose}"
            )

        self._actual_digest = await self._lookup_digest()
        if self._pinned_digest is not None and self._actual_digest is None:
            _logger.warning(
                "Không xác định được digest của %s để so với giá trị ghim: chưa sẵn sàng", self._model
            )
            return
        if self._pinned_digest is not None and self._actual_digest != self._pinned_digest:
            raise OllamaModelRejected(
                f"Digest của {self._model} là {self._actual_digest}, khác giá trị ghim {self._pinned_digest}"
            )
        self._ready = True

    async def ensure_ready(self) -> bool:
        """Kiểm lại nếu chưa sẵn sàng và đã quá khoảng chờ; `OllamaModelRejected` vẫn ném ra."""
        if self._ready:
            return True
        if self._last_check is None or self._monotonic() - self._last_check >= READINESS_RECHECK_SECONDS:
            await self.check()
        return self._ready

    async def _lookup_digest(self) -> str | None:
        """`/api/show` không trả digest nên tra qua `/api/tags`."""
        try:
            response = await self._client.get("/api/tags", timeout=self._timeout)
            response.raise_for_status()
            models: list[dict[str, Any]] = response.json().get("models", [])
        except (httpx.HTTPError, ValueError) as exc:
            _logger.warning("Không tra được digest của model: %s", type(exc).__name__)
            return None
        for entry in models:
            if self._model in (entry.get("name"), entry.get("model")) and entry.get("digest"):
                return _normalize_digest(str(entry["digest"]))
        return None
