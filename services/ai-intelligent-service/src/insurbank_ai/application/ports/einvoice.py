"""Port tra cứu hóa đơn điện tử với cơ quan thuế (thiết kế OCR, mục 5.5)."""

from typing import Protocol

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.verification import VerificationResult


class EInvoiceVerificationPort(Protocol):
    async def verify(self, extraction: InvoiceExtraction) -> VerificationResult:
        """Đối chiếu hóa đơn đã đọc với bản đăng ký. Không ném lỗi hạ tầng: trả `UNAVAILABLE`."""
        ...
