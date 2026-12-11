"""Adapter đọc hóa đơn bằng Ollama chạy local (thiết kế OCR, mục 5.2; ADR-0016).

Gọi `/api/chat` bằng httpx trực tiếp để phân loại chính xác lỗi và giữ nguyên văn đầu ra.
Khi khởi động (`check_ready`) từ chối model có khả năng `thinking` (làm chậm và tốn token vô ích,
có thể cắt cụt JSON) và model sai digest đã ghim (kết quả không tái lập được).

Ollama chưa chạy hoặc chưa kéo model lúc khởi động không phải lỗi vĩnh viễn: `extract` tự kiểm lại
(tối đa mỗi `READINESS_RECHECK_SECONDS` một lần, theo đồng hồ đơn điệu inject được) trước khi báo
`NOT_CONFIGURED`, nên không phải khởi động lại service sau khi `ollama pull`.
"""

import base64
import logging
import time
from collections.abc import Callable
from typing import Any, Final

import httpx

from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.llm.invoice_schema import parse_extraction, response_json_schema
from insurbank_ai.infrastructure.llm.prompts import Prompt

_logger = logging.getLogger(__name__)

_NUM_CTX: Final = 16384
_DIGEST_PREFIX: Final = "sha256:"
READINESS_RECHECK_SECONDS: Final = 30.0
"""Khoảng cách tối thiểu giữa hai lần kiểm lại model khi chưa sẵn sàng: không dội `/api/show` mỗi job."""


class OllamaModelRejected(RuntimeError):  # noqa: N818 - tên theo thiết kế Task 4
    """Model thinking hoặc sai digest: không cho khởi động."""


def _normalize_digest(value: str) -> str:
    """Ollama trả digest trần (hex); cấu hình có thể kèm tiền tố `sha256:`."""
    value = value.strip().lower()
    return value.removeprefix(_DIGEST_PREFIX)


class OllamaVisionExtractor:
    def __init__(
        self,
        client: httpx.AsyncClient,
        *,
        model: str,
        digest: str | None,
        prompt: Prompt,
        timeout: float,
        num_predict: int,
        monotonic: Callable[[], float] = time.monotonic,
    ) -> None:
        self._client = client
        self._model = model
        self._pinned_digest = _normalize_digest(digest) if digest else None
        self._prompt = prompt
        self._timeout = timeout
        self._num_predict = num_predict
        self._monotonic = monotonic
        self._ready = False
        self._actual_digest: str | None = None
        self._last_check: float | None = None

    @property
    def ready(self) -> bool:
        return self._ready

    @property
    def extractor_id(self) -> str:
        return "ollama"

    async def check_ready(self) -> None:
        """Kiểm tra model khi khởi động.

        Raises:
            OllamaModelRejected: model có `thinking` trong `capabilities`, hoặc digest khác giá trị ghim.
        Model chưa kéo về hoặc Ollama không trả lời: không ném, chỉ đặt `ready = False`.
        """
        # Ghi mốc trước lệnh await đầu tiên: job chạy song song thấy mốc mới và không kiểm trùng.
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
            raise OllamaModelRejected(f"Model {self._model} có khả năng thinking, không dùng cho OCR")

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

    async def _recheck_if_due(self) -> None:
        """Kiểm lại model nếu chưa sẵn sàng và đã quá khoảng chờ; `OllamaModelRejected` vẫn ném ra."""
        if self._ready:
            return
        if self._last_check is not None and self._monotonic() - self._last_check < READINESS_RECHECK_SECONDS:
            return
        await self.check_ready()

    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        await self._recheck_if_due()
        if not self._ready:
            raise ExtractorUnavailable(
                UnavailableReason.NOT_CONFIGURED, f"Model Ollama {self._model} chưa sẵn sàng"
            )
        body = {
            "model": self._model,
            "messages": [
                {
                    "role": "user",
                    "content": f"{self._prompt.text}\n\nLoại tài liệu: {invoice_type.value}",
                    "images": [base64.b64encode(image).decode("ascii")],
                }
            ],
            "format": response_json_schema(),
            "stream": False,
            "think": False,
            "options": {"temperature": 0, "num_ctx": _NUM_CTX, "num_predict": self._num_predict},
        }
        try:
            response = await self._client.post("/api/chat", json=body, timeout=self._timeout)
        except httpx.TimeoutException as exc:
            raise ExtractorUnavailable(UnavailableReason.TIMEOUT, type(exc).__name__) from exc
        except httpx.TransportError as exc:
            raise ExtractorUnavailable(UnavailableReason.CONNECTION, type(exc).__name__) from exc
        try:
            return self._result(response, invoice_type)
        except ExtractionUnparseable as unparseable:
            # Job thất bại vẫn phải truy được model, digest và prompt đã đọc (thiết kế 5.7).
            unparseable.attach_extractor(
                self.extractor_id, self._model, self._prompt.version, self._actual_digest
            )
            raise

    def _result(self, response: httpx.Response, invoice_type: InvoiceType) -> ExtractionResult:
        status = response.status_code
        if status == httpx.codes.TOO_MANY_REQUESTS:
            raise ExtractorUnavailable(UnavailableReason.RATE_LIMITED, "HTTP 429")
        if status >= 500:
            raise ExtractorUnavailable(UnavailableReason.SERVER_ERROR, f"HTTP {status}")
        if status != httpx.codes.OK:
            _logger.error("Ollama từ chối request (HTTP %s): lỗi lập trình", status)
            raise ExtractionUnparseable(f"Ollama trả HTTP {status}", response.text[:500])

        payload = response.json()
        content = str((payload.get("message") or {}).get("content") or "")
        if payload.get("done_reason") == "length":
            raise ExtractionUnparseable("Đầu ra bị cắt do chạm num_predict", content)
        extraction = parse_extraction(content, invoice_type)
        return ExtractionResult(
            extraction=extraction,
            extractor_id=self.extractor_id,
            raw_output=content,
            model_version=self._model,
            prompt_version=self._prompt.version,
            model_digest=self._actual_digest,
        )
