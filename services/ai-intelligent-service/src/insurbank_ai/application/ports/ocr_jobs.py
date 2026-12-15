"""Port lưu job OCR bất đồng bộ (thiết kế OCR, mục 5.7).

Vòng đời: `submit` (PENDING) → `claim` (PROCESSING, có hạn giữ) → `complete` / `fail` / `release`.
Mọi thao tác sau `claim` đều có điều kiện theo `lease_token`: worker đã mất hạn giữ (job bị worker
khác nhận lại) thì ghi kết quả bị từ chối (trả `False`), nên mỗi job chỉ kết thúc đúng một lần.
"""

from collections.abc import Mapping
from dataclasses import dataclass
from datetime import datetime, timedelta
from enum import StrEnum
from typing import Final, Protocol
from uuid import UUID

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.domain.invoice.extraction import InvoiceType

MAX_ATTEMPTS: Final = 3
"""Số lần nhận job tối đa (khớp CHECK `attempts BETWEEN 0 AND 3` của bảng `ocr_job`)."""


class JobStatus(StrEnum):
    PENDING = "PENDING"
    PROCESSING = "PROCESSING"
    SUCCEEDED = "SUCCEEDED"
    FAILED = "FAILED"


class FailureReason(StrEnum):
    """Mã lỗi kết thúc job; bên gọi `fail` có thể truyền mã khác (VD `EXTRACTION_UNPARSEABLE`).

    Cột `failure_reason` là văn bản tự do (không có CHECK), nên thêm mã không cần migration.
    """

    EXTRACTORS_UNAVAILABLE = "EXTRACTORS_UNAVAILABLE"
    """Mọi model không trả lời ở cả MAX_ATTEMPTS lần nhận (repository tự ghi trong `release`)."""
    ATTEMPTS_EXHAUSTED = "ATTEMPTS_EXHAUSTED"
    """Hết hạn giữ ở lần nhận cuối (worker chết giữa chừng)."""
    PROCESSING_ERROR = "PROCESSING_ERROR"
    """Lỗi không lường trước (bug, DB lỗi...) ở lần nhận cuối: tách khỏi EXTRACTORS_UNAVAILABLE để
    kiểm toán không đổ lỗi cho model."""


@dataclass(frozen=True)
class Owner:
    """Chủ sở hữu job là cặp (`azp`, `sub`) của JWT, không chỉ `azp` (thiết kế 5.8, chống IDOR)."""

    client_id: str
    subject: str


@dataclass(frozen=True)
class NewJob:
    owner: Owner
    invoice_type: InvoiceType
    image: bytes
    image_sha256: str
    data_class: DataClass


@dataclass(frozen=True)
class ClaimedJob:
    id: UUID
    lease_token: UUID
    """Định danh lần nhận này; mọi lệnh ghi kết quả phải khớp token."""
    attempts: int
    """Số lần đã nhận, tính cả lần này (1..MAX_ATTEMPTS)."""
    invoice_type: InvoiceType
    image: bytes
    data_class: DataClass


@dataclass(frozen=True)
class JobView:
    id: UUID
    status: JobStatus
    created_at: datetime
    completed_at: datetime | None
    failure_reason: str | None
    result: Mapping[str, object] | None
    extractor: Mapping[str, str | None] | None
    """Khóa `extractor_id`, `model`, `model_digest`, `prompt_version`, `fallback_reason`; có cả khi
    FAILED vì đầu ra hỏng. `None` khi chưa có model nào trả lời. Giữ lại kể cả sau khi dọn dữ liệu."""
    purged_at: datetime | None
    data_class: DataClass
    """Nhãn của ảnh gốc, còn cả sau khi xóa ảnh. Thẩm định dùng nó để chọn LLM (chỉ `SYNTHETIC` lên
    Gemini)."""


@dataclass(frozen=True)
class ExtractorAudit:
    """Dấu vết kiểm toán của extractor đã đọc ảnh, ghi cả khi job FAILED (thiết kế 5.7): AI đọc sai thì
    vẫn phải truy được model, digest, prompt nào đã đọc và vì sao không dùng Gemini."""

    extractor_id: str
    model: str | None = None
    model_digest: str | None = None
    prompt_version: str | None = None
    fallback_reason: str | None = None


@dataclass(frozen=True)
class CompletedJob:
    result: Mapping[str, object]
    raw_output: str
    extractor_id: str
    model: str | None
    model_digest: str | None
    prompt_version: str | None
    fallback_reason: str | None


class OcrJobRepository(Protocol):
    async def submit(self, job: NewJob) -> JobView:
        """Tạo job PENDING; cùng chủ, cùng loại, cùng ảnh mà job cũ còn hiệu lực thì trả job đang có."""
        ...

    async def get(self, job_id: UUID, owner: Owner) -> JobView | None:
        """`None` nếu không có job hoặc job của chủ khác (không lộ việc job tồn tại)."""
        ...

    async def claim(self, lease: timedelta) -> ClaimedJob | None:
        """Nhận job cũ nhất đang chờ (hoặc PROCESSING hết hạn giữ), giữ trong `lease`."""
        ...

    async def complete(self, job: ClaimedJob, done: CompletedJob) -> bool:
        """SUCCEEDED, ghi kết quả, xóa ảnh. `False` nếu đã mất hạn giữ (lease_token không khớp)."""
        ...

    async def fail(
        self,
        job: ClaimedJob,
        reason: str,
        raw_output: str | None = None,
        extractor: ExtractorAudit | None = None,
    ) -> bool:
        """FAILED với `reason`, xóa ảnh; có `extractor` thì ghi vào các cột kiểm toán.
        `False` nếu đã mất hạn giữ."""
        ...

    async def release(self, job: ClaimedJob, retry_after: timedelta) -> bool:
        """Trả job về PENDING, thử lại sau `retry_after`; lần nhận thứ MAX_ATTEMPTS thì
        FAILED / `EXTRACTORS_UNAVAILABLE`. `False` nếu đã mất hạn giữ."""
        ...

    async def expire_exhausted(self) -> int:
        """PROCESSING hết hạn giữ mà đã nhận đủ MAX_ATTEMPTS lần → FAILED / `ATTEMPTS_EXHAUSTED`."""
        ...

    async def purge(self, older_than: timedelta) -> int:
        """Xóa ảnh, `result`, `raw_output` của job đã kết thúc quá `older_than`; giữ cột kiểm toán."""
        ...
