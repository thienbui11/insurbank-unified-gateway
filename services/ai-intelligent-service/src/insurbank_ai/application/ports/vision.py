"""Port đọc hóa đơn bằng Vision model (thiết kế OCR, mục 5.6; ADR-0009).

Adapter thật (Gemini Flash, Ollama Qwen2.5-VL) viết ở tuần 6; tuần 5 chỉ có extractor giả. Kết quả
chưa có độ tin cậy theo trường: ý nghĩa `field_confidence` là quyết định còn mở của Thien.
"""

from dataclasses import dataclass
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


class VisionExtractorPort(Protocol):
    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        """Đọc đúng chữ in trên ảnh, không "sửa giúp" số sai; kiểm tra là việc của `validate()`."""
        ...
