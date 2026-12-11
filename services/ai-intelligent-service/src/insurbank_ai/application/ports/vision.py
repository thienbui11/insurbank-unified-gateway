"""Port đọc hóa đơn bằng Vision model (thiết kế OCR, mục 5.6; ADR-0009).

Adapter thật (Gemini Flash, Ollama Qwen2.5-VL) viết ở tuần 6; tuần 5 chỉ có extractor giả. Kết quả
chưa có độ tin cậy theo trường: ý nghĩa `field_confidence` là quyết định còn mở của Thien.
"""

from dataclasses import dataclass
from enum import StrEnum
from typing import Protocol

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType


@dataclass(frozen=True)
class ExtractionResult:
    extraction: InvoiceExtraction
    extractor_id: str
    """Ví dụ `fake:PERFECT`, `gemini`, `ollama`: ghi vào báo cáo và kết quả thẩm định."""
    raw_output: str
    """Nguyên văn đầu ra của model (JSON), giữ lại để kiểm toán: AI đọc gì thì phải truy được."""
    model_version: str | None = None
    prompt_version: str | None = None
    model_digest: str | None = None
    """Digest của model chạy local (Ollama), để tái lập kết quả."""
    fallback_reason: str | None = None
    """Lý do chuyển sang extractor dự phòng (`UnavailableReason`), None nếu dùng extractor chính."""


class VisionExtractorPort(Protocol):
    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        """Đọc đúng chữ in trên ảnh, không "sửa giúp" số sai; kiểm tra là việc của `validate()`."""
        ...


class UnavailableReason(StrEnum):
    RATE_LIMITED = "RATE_LIMITED"
    SERVER_ERROR = "SERVER_ERROR"
    TIMEOUT = "TIMEOUT"
    CONNECTION = "CONNECTION"
    AUTH = "AUTH"
    BLOCKED = "BLOCKED"
    NOT_CONFIGURED = "NOT_CONFIGURED"


class ExtractorUnavailable(Exception):  # noqa: N818 - tên theo thiết kế mục 5.3
    """Extractor không dùng được lúc này (hết hạn mức, lỗi mạng...): chuỗi dự phòng thử extractor kế."""

    def __init__(self, reason: UnavailableReason, detail: str) -> None:
        super().__init__(f"Extractor không khả dụng ({reason}): {detail}")
        self.reason = reason
        self.detail = detail


class ExtractionUnparseable(Exception):  # noqa: N818 - tên theo thiết kế mục 5.3
    """Model trả về nhưng không parse được thành hóa đơn; giữ nguyên văn để kiểm toán.

    Job thất bại vẫn phải truy được model nào, prompt nào đã đọc (thiết kế 5.7): adapter gắn metadata
    bằng `attach_extractor`, chuỗi dự phòng gắn `fallback_reason`. Mặc định `None` để parser dùng chung
    (`parse_extraction`) không cần biết extractor nào gọi nó.
    """

    def __init__(
        self,
        detail: str,
        raw_output: str,
        *,
        extractor_id: str | None = None,
        model_version: str | None = None,
        prompt_version: str | None = None,
        model_digest: str | None = None,
        fallback_reason: str | None = None,
    ) -> None:
        super().__init__(f"Không đọc được đầu ra của model: {detail}")
        self.detail = detail
        self.raw_output = raw_output
        self.extractor_id = extractor_id
        self.model_version = model_version
        self.prompt_version = prompt_version
        self.model_digest = model_digest
        self.fallback_reason = fallback_reason

    def attach_extractor(
        self,
        extractor_id: str,
        model_version: str | None,
        prompt_version: str | None,
        model_digest: str | None = None,
    ) -> None:
        """Ghi extractor đã tạo ra đầu ra hỏng; adapter gọi rồi `raise` lại chính lỗi này."""
        self.extractor_id = extractor_id
        self.model_version = model_version
        self.prompt_version = prompt_version
        self.model_digest = model_digest
