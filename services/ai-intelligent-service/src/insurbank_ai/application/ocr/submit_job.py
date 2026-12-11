"""Use case nộp ảnh hóa đơn để đọc bất đồng bộ (thiết kế OCR, mục 5.7).

Kiểm tra theo thứ tự rẻ trước: kích thước, rồi magic bytes. `content_type` do client khai nên không
được tin; chỉ byte đầu của file quyết định định dạng.
"""

import hashlib
from typing import Final

from insurbank_ai.application.ocr.data_class import read_data_class
from insurbank_ai.application.ports.ocr_jobs import JobView, NewJob, OcrJobRepository, Owner
from insurbank_ai.domain.invoice.extraction import InvoiceType

_PNG_MAGIC: Final = b"\x89PNG\r\n\x1a\n"
_JPEG_MAGIC: Final = b"\xff\xd8\xff"


class ImageTooLarge(Exception):  # noqa: N818 - tên theo thiết kế
    def __init__(self, size: int, max_bytes: int) -> None:
        super().__init__(f"Ảnh {size} byte vượt giới hạn {max_bytes} byte")
        self.size = size
        self.max_bytes = max_bytes


class UnsupportedImageType(Exception):  # noqa: N818 - tên theo thiết kế
    def __init__(self) -> None:
        super().__init__("Chỉ nhận ảnh PNG hoặc JPEG")


class SubmitOcrJob:
    def __init__(self, repo: OcrJobRepository, max_bytes: int) -> None:
        self._repo = repo
        self._max_bytes = max_bytes

    @property
    def max_bytes(self) -> int:
        """Giới hạn kích thước ảnh; biên HTTP dùng để từ chối sớm body quá lớn."""
        return self._max_bytes

    async def __call__(
        self, owner: Owner, invoice_type: InvoiceType, image: bytes, content_type: str
    ) -> JobView:
        # content_type cố ý không dùng: header do client khai, không phải bằng chứng về nội dung.
        del content_type
        if len(image) > self._max_bytes:
            raise ImageTooLarge(len(image), self._max_bytes)
        if not image.startswith((_PNG_MAGIC, _JPEG_MAGIC)):
            raise UnsupportedImageType
        return await self._repo.submit(
            NewJob(
                owner=owner,
                invoice_type=invoice_type,
                image=image,
                image_sha256=hashlib.sha256(image).hexdigest(),
                data_class=read_data_class(image),
            )
        )
