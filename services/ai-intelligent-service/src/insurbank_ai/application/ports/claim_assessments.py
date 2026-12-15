"""Port lưu kết quả thẩm định (bảng `claim_assessments`, thiết kế tuần 8 mục 12).

Một bản ghi thuộc về một chủ sở hữu (cặp `azp`/`sub`, `sub` của JWT) và một `Idempotency-Key`. Chống
trùng nằm ở unique index `(client_id, subject, idempotency_key)`, không ở bước "đọc rồi chèn".
"""

from collections.abc import Mapping
from dataclasses import dataclass
from datetime import datetime
from decimal import Decimal
from typing import Protocol
from uuid import UUID

from insurbank_ai.application.ports.ocr_jobs import Owner


@dataclass(frozen=True)
class NewAssessment:
    owner: Owner
    idempotency_key: str
    request_hash: str
    """SHA-256 (hex) của request đã chuẩn hóa: cùng khóa mà khác hash là dùng lại khóa sai cách."""
    claim_id: str
    ocr_job_id: UUID
    product_version: str
    decision: str
    claimed_amount: Decimal | None
    covered_amount: Decimal | None
    approved_amount: Decimal | None
    currency: str
    fraud_score: int | None
    audit_status: str
    model: str | None
    prompt_version: str | None
    result: Mapping[str, object]
    """Cây JSON thuần của `assessment_record`."""


@dataclass(frozen=True)
class StoredAssessment:
    id: UUID
    request_hash: str
    ocr_job_id: UUID
    created_at: datetime
    result: Mapping[str, object]


@dataclass(frozen=True)
class SaveOutcome:
    stored: StoredAssessment
    created: bool
    """`False`: đã có bản ghi cùng chủ sở hữu và cùng khóa (request song song thắng trước); `stored` là
    bản đã có, bản vừa tính bị bỏ."""


class ClaimAssessmentRepository(Protocol):
    async def find_by_key(self, owner: Owner, idempotency_key: str) -> StoredAssessment | None: ...

    async def save(self, assessment: NewAssessment) -> SaveOutcome:
        """Chèn; trùng `(chủ sở hữu, khóa)` thì trả bản đã có với `created=False`."""
        ...

    async def get(self, assessment_id: UUID, owner: Owner) -> StoredAssessment | None:
        """`None` nếu không có hoặc của chủ khác (không lộ việc bản ghi tồn tại)."""
        ...
