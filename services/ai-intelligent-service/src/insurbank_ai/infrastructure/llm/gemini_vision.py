"""Adapter đọc hóa đơn bằng Gemini REST `generateContent` (thiết kế OCR, mục 5.2 và 5.3; ADR-0009).

Tài liệu đã đối chiếu:
- https://ai.google.dev/gemini-api/docs/generate-content/structured-output (JSON Schema, `responseJsonSchema`)
- https://ai.google.dev/gemini-api/docs/generate-content/thinking (`thinkingConfig.thinkingBudget`)
- https://ai.google.dev/gemini-api/docs/generate-content/safety-settings (`promptFeedback`, `finishReason`)

HTTP 404 (sai `GEMINI_MODEL`) là lỗi cấu hình như 401/403: `NOT_CONFIGURED` + log ERROR để chuỗi
chuyển sang Ollama; 4xx khác (400...) là lỗi lập trình: `ExtractionUnparseable`.

Hai quyết định đáng nhớ:
- **Cổng giả lập lớp 2**: adapter tự đọc nhãn `data_class` trên đúng các byte sắp gửi; ảnh không phải
  `SYNTHETIC` thì ném `NotSyntheticImageError` trước khi chạm mạng (lớp 1 nằm ở composition root).
- **Khóa API chỉ đi qua header `x-goog-api-key`**, không bao giờ vào URL, thông điệp lỗi hay log.
  Log và `detail` của lỗi không chứa nội dung hóa đơn hay đầu ra thô.

Tài liệu chỉ minh họa `$ref` tới `#`, chưa cam kết hỗ trợ `$defs`, nên schema Pydantic được inline
`$ref`/`$defs` trước khi gửi (`inline_schema_refs`).
"""

import base64
import logging
from typing import Any, Final

import httpx
from pydantic import SecretStr

from insurbank_ai.application.ocr.data_class import DataClass, read_data_class
from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.infrastructure.llm.invoice_schema import parse_extraction, response_json_schema
from insurbank_ai.infrastructure.llm.prompts import Prompt
from insurbank_ai.infrastructure.llm.usage import gemini_usage

_logger = logging.getLogger(__name__)

_ENDPOINT: Final = "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
_PNG_MAGIC: Final = b"\x89PNG\r\n\x1a\n"
_JPEG_MAGIC: Final = b"\xff\xd8\xff"
# finishReason nghĩa là Gemini từ chối nội dung (không phải lỗi định dạng đầu ra).
_BLOCKED_FINISH_REASONS: Final = frozenset(
    {"SAFETY", "RECITATION", "BLOCKLIST", "PROHIBITED_CONTENT", "SPII", "IMAGE_SAFETY", "LANGUAGE"}
)
_DYNAMIC_THINKING: Final = -1


class NotSyntheticImageError(RuntimeError):
    """Lỗi lập trình: ảnh không mang nhãn SYNTHETIC đã tới adapter Gemini (không gửi đi)."""


def inline_schema_refs(schema: dict[str, Any]) -> dict[str, Any]:
    """Thay mọi `{"$ref": "#/$defs/X"}` bằng nội dung của `X` và bỏ `$defs`."""
    defs: dict[str, Any] = schema.get("$defs", {})

    def resolve(node: Any) -> Any:
        if isinstance(node, dict):
            ref = node.get("$ref")
            if isinstance(ref, str):
                name = ref.removeprefix("#/$defs/")
                return resolve(defs[name])
            return {key: resolve(value) for key, value in node.items() if key != "$defs"}
        if isinstance(node, list):
            return [resolve(item) for item in node]
        return node

    resolved: dict[str, Any] = resolve(schema)
    return resolved


def _mime_type(image: bytes) -> str:
    if image.startswith(_PNG_MAGIC):
        return "image/png"
    if image.startswith(_JPEG_MAGIC):
        return "image/jpeg"
    raise NotSyntheticImageError("Định dạng ảnh không phải PNG/JPEG")


class GeminiVisionExtractor:
    def __init__(
        self,
        client: httpx.AsyncClient,
        *,
        api_key: SecretStr | None,
        model: str,
        prompt: Prompt,
        timeout: float,
        thinking: bool,
    ) -> None:
        self._client = client
        self._api_key = api_key
        self._model = model
        self._prompt = prompt
        self._timeout = timeout
        self._thinking = thinking

    @property
    def extractor_id(self) -> str:
        return "gemini"

    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        # Lớp 2 của cổng giả lập: kiểm tra trước mọi việc khác, trên đúng byte sắp gửi.
        if read_data_class(image) is not DataClass.SYNTHETIC:
            raise NotSyntheticImageError("Ảnh không có nhãn data_class=SYNTHETIC: từ chối gửi lên Gemini")
        if self._api_key is None or not self._api_key.get_secret_value():
            raise ExtractorUnavailable(UnavailableReason.NOT_CONFIGURED, "Chưa cấu hình GEMINI_API_KEY")

        mime_type = _mime_type(image)
        response = await self._post(image, mime_type, invoice_type, self._api_key.get_secret_value())
        usage: TokenUsage | None = None
        try:
            payload = checked_payload(response)
            usage = gemini_usage(payload)
            text = candidate_text(payload)
            extraction = parse_extraction(text, invoice_type)
        except ExtractionUnparseable as unparseable:
            # Job thất bại vẫn phải truy được model và prompt đã đọc (thiết kế 5.7).
            unparseable.attach_extractor(self.extractor_id, self._model, self._prompt.version)
            unparseable.usage = usage
            raise
        return ExtractionResult(
            extraction=extraction,
            extractor_id=self.extractor_id,
            raw_output=text,
            model_version=self._model,
            prompt_version=self._prompt.version,
            usage=usage,
        )

    async def _post(
        self, image: bytes, mime_type: str, invoice_type: InvoiceType, api_key: str
    ) -> httpx.Response:
        body = {
            "contents": [
                {
                    "role": "user",
                    "parts": [
                        {
                            "inline_data": {
                                "mime_type": mime_type,
                                "data": base64.b64encode(image).decode("ascii"),
                            }
                        },
                        {"text": f"{self._prompt.text}\n\nLoại tài liệu: {invoice_type.value}"},
                    ],
                }
            ],
            "generationConfig": {
                "temperature": 0,
                "responseMimeType": "application/json",
                "responseJsonSchema": inline_schema_refs(response_json_schema()),
                "thinkingConfig": {"thinkingBudget": _DYNAMIC_THINKING if self._thinking else 0},
            },
        }
        try:
            return await self._client.post(
                _ENDPOINT.format(model=self._model),
                json=body,
                headers={"x-goog-api-key": api_key},
                timeout=self._timeout,
            )
        except httpx.TimeoutException as exc:
            raise ExtractorUnavailable(UnavailableReason.TIMEOUT, type(exc).__name__) from None
        except httpx.TransportError as exc:
            raise ExtractorUnavailable(UnavailableReason.CONNECTION, type(exc).__name__) from None


def checked_payload(response: httpx.Response) -> dict[str, Any]:
    status = response.status_code
    if status == httpx.codes.TOO_MANY_REQUESTS:
        raise ExtractorUnavailable(UnavailableReason.RATE_LIMITED, "HTTP 429")
    if status in (httpx.codes.UNAUTHORIZED, httpx.codes.FORBIDDEN):
        _logger.error("Gemini từ chối xác thực (HTTP %s): kiểm tra GEMINI_API_KEY", status)
        raise ExtractorUnavailable(UnavailableReason.AUTH, f"HTTP {status}")
    if status == httpx.codes.NOT_FOUND:
        _logger.error("Gemini trả HTTP 404: kiểm tra GEMINI_MODEL")
        raise ExtractorUnavailable(UnavailableReason.NOT_CONFIGURED, "HTTP 404")
    if status >= 500:
        raise ExtractorUnavailable(UnavailableReason.SERVER_ERROR, f"HTTP {status}")
    if status != httpx.codes.OK:
        _logger.error("Gemini từ chối request (HTTP %s): lỗi lập trình", status)
        raise ExtractionUnparseable(f"Gemini trả HTTP {status}", response.text[:500])
    try:
        payload = response.json()
    except ValueError as exc:
        raise ExtractionUnparseable("Phản hồi Gemini không phải JSON", response.text[:500]) from exc
    if not isinstance(payload, dict):
        raise ExtractionUnparseable("Phản hồi Gemini không phải đối tượng JSON", response.text[:500])
    return payload


def candidate_text(payload: dict[str, Any]) -> str:
    block_reason = (payload.get("promptFeedback") or {}).get("blockReason")
    if block_reason:
        raise ExtractorUnavailable(UnavailableReason.BLOCKED, f"promptFeedback.blockReason={block_reason}")
    candidates = payload.get("candidates") or []
    if not candidates:
        raise ExtractorUnavailable(UnavailableReason.BLOCKED, "Gemini không trả candidate nào")
    candidate = candidates[0]
    finish_reason = candidate.get("finishReason")
    if finish_reason in _BLOCKED_FINISH_REASONS:
        raise ExtractorUnavailable(UnavailableReason.BLOCKED, f"finishReason={finish_reason}")
    parts = (candidate.get("content") or {}).get("parts") or []
    # Bỏ phần "thought" (tóm tắt suy nghĩ) nếu có; chỉ lấy văn bản trả lời.
    text = "".join(str(part.get("text", "")) for part in parts if not part.get("thought"))
    if finish_reason == "MAX_TOKENS":
        raise ExtractionUnparseable("Đầu ra bị cắt do chạm giới hạn token", text)
    if not text.strip():
        raise ExtractorUnavailable(
            UnavailableReason.BLOCKED, f"Gemini không trả nội dung (finishReason={finish_reason})"
        )
    return text
