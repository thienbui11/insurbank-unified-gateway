"""Repository kết quả thẩm định trên PostgreSQL bằng SQLAlchemy Core (thiết kế tuần 8, mục 12).

- `save` chèn trước, trùng `uq_claim_assessments_idempotency` thì đọc lại bản đã có: chống trùng nằm ở
  unique index, không ở bước "đọc rồi chèn" (có khe hở giữa hai bước khi hai request chạy song song).
- READ COMMITTED: nếu request khác vừa chèn cùng khóa mà chưa commit, `INSERT` chờ transaction kia kết
  thúc rồi mới báo vi phạm, nên lần đọc lại thấy được bản ghi. Bản ghi không bao giờ bị xóa, nên đọc lại
  luôn thấy.
- Mỗi phương thức là một transaction ngắn, không gọi ra ngoài. Thời điểm lấy từ `Clock`.
"""

from typing import Any, Final
from uuid import UUID

from sqlalchemy import (
    CHAR,
    TIMESTAMP,
    Column,
    MetaData,
    Numeric,
    Row,
    SmallInteger,
    String,
    Table,
    insert,
    select,
)
from sqlalchemy.dialects.postgresql import JSONB
from sqlalchemy.dialects.postgresql import UUID as PG_UUID
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.application.ports.claim_assessments import NewAssessment, SaveOutcome, StoredAssessment
from insurbank_ai.application.ports.ocr_jobs import Owner
from insurbank_ai.application.ports.system import Clock, IdGenerator
from insurbank_ai.infrastructure.persistence.integrity import violated_constraint

_IDEMPOTENCY_CONSTRAINT: Final = "uq_claim_assessments_idempotency"

_metadata = MetaData()

# Bản Core của bảng do Alembic migration 0003 tạo (Alembic là nguồn sự thật; ở đây chỉ cần kiểu cột).
_table = Table(
    "claim_assessments",
    _metadata,
    Column("id", PG_UUID(as_uuid=True), primary_key=True),
    Column("client_id", String(255), nullable=False),
    Column("subject", String(255), nullable=False),
    Column("idempotency_key", String(128), nullable=False),
    Column("request_hash", CHAR(64), nullable=False),
    Column("claim_id", String(64), nullable=False),
    Column("ocr_job_id", PG_UUID(as_uuid=True), nullable=False),
    Column("product_version", String(40), nullable=False),
    Column("decision", String(20), nullable=False),
    Column("claimed_amount", Numeric(19, 2), nullable=True),
    Column("covered_amount", Numeric(19, 2), nullable=True),
    Column("approved_amount", Numeric(19, 2), nullable=True),
    Column("currency", CHAR(3), nullable=False),
    Column("fraud_score", SmallInteger, nullable=True),
    Column("audit_status", String(20), nullable=False),
    Column("model", String(200), nullable=True),
    Column("prompt_version", String(60), nullable=True),
    Column("result", JSONB, nullable=False),
    Column("created_at", TIMESTAMP(timezone=True), nullable=False),
)

_c = _table.c
_STORED_COLUMNS: Final = (_c.id, _c.request_hash, _c.ocr_job_id, _c.created_at, _c.result)


def _to_stored(row: Row[*tuple[Any, ...]]) -> StoredAssessment:
    return StoredAssessment(
        id=row.id,
        request_hash=row.request_hash,
        ocr_job_id=row.ocr_job_id,
        created_at=row.created_at,
        result=row.result,
    )


class PostgresClaimAssessmentRepository:
    def __init__(self, engine: AsyncEngine, clock: Clock, ids: IdGenerator) -> None:
        self._engine = engine
        self._clock = clock
        self._ids = ids

    async def find_by_key(self, owner: Owner, idempotency_key: str) -> StoredAssessment | None:
        stmt = select(*_STORED_COLUMNS).where(
            _c.client_id == owner.client_id,
            _c.subject == owner.subject,
            _c.idempotency_key == idempotency_key,
        )
        async with self._engine.begin() as conn:
            row = (await conn.execute(stmt)).one_or_none()
        return None if row is None else _to_stored(row)

    async def save(self, assessment: NewAssessment) -> SaveOutcome:
        a = assessment
        stmt = (
            insert(_table)
            .values(
                id=self._ids.new_id(),
                client_id=a.owner.client_id,
                subject=a.owner.subject,
                idempotency_key=a.idempotency_key,
                request_hash=a.request_hash,
                claim_id=a.claim_id,
                ocr_job_id=a.ocr_job_id,
                product_version=a.product_version,
                decision=a.decision,
                claimed_amount=a.claimed_amount,
                covered_amount=a.covered_amount,
                approved_amount=a.approved_amount,
                currency=a.currency,
                fraud_score=a.fraud_score,
                audit_status=a.audit_status,
                model=a.model,
                prompt_version=a.prompt_version,
                result=dict(a.result),
                created_at=self._clock.now(),
            )
            .returning(*_STORED_COLUMNS)
        )
        try:
            async with self._engine.begin() as conn:
                return SaveOutcome(_to_stored((await conn.execute(stmt)).one()), created=True)
        except IntegrityError as error:
            if violated_constraint(error) != _IDEMPOTENCY_CONSTRAINT:
                raise
        existing = await self.find_by_key(a.owner, a.idempotency_key)
        if existing is None:  # bất biến: bản ghi không bao giờ bị xóa
            raise RuntimeError("Trùng Idempotency-Key nhưng không đọc lại được bản ghi đã có")
        return SaveOutcome(existing, created=False)

    async def get(self, assessment_id: UUID, owner: Owner) -> StoredAssessment | None:
        # Chủ sở hữu nằm trong điều kiện truy vấn: bản ghi của người khác và bản ghi không tồn tại trông
        # giống hệt nhau với bên gọi (API trả 404 cho cả hai).
        stmt = select(*_STORED_COLUMNS).where(
            _c.id == assessment_id,
            _c.client_id == owner.client_id,
            _c.subject == owner.subject,
        )
        async with self._engine.begin() as conn:
            row = (await conn.execute(stmt)).one_or_none()
        return None if row is None else _to_stored(row)
