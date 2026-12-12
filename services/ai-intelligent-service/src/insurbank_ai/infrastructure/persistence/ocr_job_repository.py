"""Repository job OCR trên PostgreSQL bằng SQLAlchemy Core (thiết kế OCR, mục 5.7).

Đúng đắn khi nhiều worker (nhiều bản service) chạy song song dựa vào database, không dựa vào khóa
trong tiến trình:

- `claim` là **một câu** `UPDATE ... WHERE id = (SELECT ... FOR UPDATE SKIP LOCKED LIMIT 1)
  RETURNING`: hai worker không bao giờ nhận cùng một job trong cùng hạn giữ.
- Mỗi lần nhận sinh `lease_token` mới. `complete` / `fail` / `release` chỉ cập nhật khi khớp
  `id` + `lease_token` + `PROCESSING`; worker đã mất hạn giữ nhận `False`, nên mỗi job kết thúc
  đúng một lần.
- `submit` chống trùng bằng partial unique index `uq_ocr_job_active_image`, không bằng
  "đọc trước rồi chèn" (có khe hở giữa hai bước).

Thời điểm luôn lấy từ `Clock` và truyền vào SQL làm tham số, không dùng `now()` của PostgreSQL,
để test điều khiển được thời gian. Mỗi phương thức là một transaction ngắn, không gọi ra ngoài.
"""

from collections.abc import Mapping
from datetime import timedelta
from typing import Any, Final
from uuid import UUID

from sqlalchemy import (
    CHAR,
    TIMESTAMP,
    Column,
    ColumnElement,
    Integer,
    MetaData,
    Row,
    String,
    Table,
    Text,
    and_,
    insert,
    literal_column,
    null,
    or_,
    select,
    update,
)
from sqlalchemy.dialects.postgresql import BYTEA, JSONB
from sqlalchemy.dialects.postgresql import UUID as PG_UUID
from sqlalchemy.exc import IntegrityError
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.application.ports.ocr_jobs import (
    MAX_ATTEMPTS,
    ClaimedJob,
    CompletedJob,
    ExtractorAudit,
    FailureReason,
    JobStatus,
    JobView,
    NewJob,
    Owner,
)
from insurbank_ai.application.ports.system import Clock, IdGenerator
from insurbank_ai.domain.invoice.extraction import InvoiceType

_ACTIVE_IMAGE_CONSTRAINT: Final = "uq_ocr_job_active_image"
_SUBMIT_TRIES: Final = 3

_metadata = MetaData()

# Bản Core của bảng do Alembic migration 0001 tạo (Alembic là nguồn sự thật; ở đây chỉ cần kiểu cột).
_ocr_job = Table(
    "ocr_job",
    _metadata,
    Column("id", PG_UUID(as_uuid=True), primary_key=True),
    Column("client_id", String(255), nullable=False),
    Column("subject", String(255), nullable=False),
    Column("invoice_type", String(40), nullable=False),
    Column("image_sha256", CHAR(64), nullable=False),
    Column("data_class", String(20), nullable=False),
    Column("image", BYTEA, nullable=True),
    Column("status", String(20), nullable=False),
    Column("attempts", Integer, nullable=False),
    Column("lease_token", PG_UUID(as_uuid=True), nullable=True),
    Column("locked_until", TIMESTAMP(timezone=True), nullable=True),
    Column("failure_reason", String(60), nullable=True),
    # none_as_null: Python None ghi thành SQL NULL, không thành JSON `null`.
    Column("result", JSONB(none_as_null=True), nullable=True),
    Column("raw_output", Text, nullable=True),
    Column("extractor_id", String(60), nullable=True),
    Column("model", String(120), nullable=True),
    Column("model_digest", String(120), nullable=True),
    Column("prompt_version", String(60), nullable=True),
    Column("fallback_reason", String(120), nullable=True),
    Column("created_at", TIMESTAMP(timezone=True), nullable=False),
    Column("updated_at", TIMESTAMP(timezone=True), nullable=False),
    Column("completed_at", TIMESTAMP(timezone=True), nullable=True),
    Column("purged_at", TIMESTAMP(timezone=True), nullable=True),
)

_c = _ocr_job.c
_VIEW_COLUMNS: Final = (
    _c.id,
    _c.status,
    _c.created_at,
    _c.completed_at,
    _c.failure_reason,
    _c.result,
    _c.extractor_id,
    _c.model,
    _c.model_digest,
    _c.prompt_version,
    _c.fallback_reason,
    _c.purged_at,
)


def _status_in(column: ColumnElement[str], *statuses: JobStatus) -> ColumnElement[bool]:
    """`status IN ('A', 'B')` với hằng số viết thẳng vào SQL, không phải tham số bind.

    Lý do: partial index `ix_ocr_job_claimable ... WHERE status IN ('PENDING','PROCESSING')` chỉ được
    dùng khi planner chứng minh được điều kiện của câu truy vấn kéo theo điều kiện của index. Với
    tham số bind và generic plan (asyncpg dùng prepared statement), planner không chứng minh được.
    Giá trị lấy từ `JobStatus` (hằng số trong code), không phải dữ liệu người dùng.
    """
    return column.in_([literal_column(f"'{status.value}'") for status in statuses])


_ENDED: Final[Mapping[str, object]] = {"image": null(), "lease_token": None, "locked_until": None}
"""Job kết thúc: xóa ảnh (không giữ dữ liệu khách hàng lâu hơn cần thiết) và bỏ hạn giữ."""


def _held(job: ClaimedJob) -> ColumnElement[bool]:
    """Worker còn giữ job: đúng id, đúng token của lần nhận này, job vẫn PROCESSING."""
    return and_(
        _c.id == job.id,
        _c.lease_token == job.lease_token,
        _status_in(_c.status, JobStatus.PROCESSING),
    )


def _to_view(row: Row[*tuple[Any, ...]]) -> JobView:
    extractor: Mapping[str, str | None] | None = None
    if row.extractor_id is not None:
        extractor = {
            "extractor_id": row.extractor_id,
            "model": row.model,
            "model_digest": row.model_digest,
            "prompt_version": row.prompt_version,
            "fallback_reason": row.fallback_reason,
        }
    return JobView(
        id=row.id,
        status=JobStatus(row.status),
        created_at=row.created_at,
        completed_at=row.completed_at,
        failure_reason=row.failure_reason,
        result=row.result,
        extractor=extractor,
        purged_at=row.purged_at,
    )


def _violated_constraint(error: IntegrityError) -> str | None:
    """Tên ràng buộc bị vi phạm, lấy từ lỗi asyncpg gốc (nằm trong chuỗi `__cause__` của `orig`)."""
    cause: BaseException | None = error.orig
    while cause is not None:
        name = getattr(cause, "constraint_name", None)
        if isinstance(name, str):
            return name
        cause = cause.__cause__
    return None


class PostgresOcrJobRepository:
    def __init__(self, engine: AsyncEngine, clock: Clock, ids: IdGenerator) -> None:
        self._engine = engine
        self._clock = clock
        self._ids = ids

    async def submit(self, job: NewJob) -> JobView:
        # Chèn trước, trùng thì đọc lại. Nếu job đang có vừa chuyển FAILED hoặc bị dọn giữa hai bước
        # (đọc lại không thấy), index không còn chặn nữa: thử chèn lại, tối đa _SUBMIT_TRIES lần.
        for _ in range(_SUBMIT_TRIES):
            try:
                return await self._insert(job)
            except IntegrityError as error:
                if _violated_constraint(error) != _ACTIVE_IMAGE_CONSTRAINT:
                    raise
            existing = await self._find_active(job)
            if existing is not None:
                return existing
        raise RuntimeError(f"Không tạo được job OCR sau {_SUBMIT_TRIES} lần thử do tranh chấp ảnh trùng")

    async def _insert(self, job: NewJob) -> JobView:
        now = self._clock.now()
        stmt = (
            insert(_ocr_job)
            .values(
                id=self._ids.new_id(),
                client_id=job.owner.client_id,
                subject=job.owner.subject,
                invoice_type=job.invoice_type.value,
                image_sha256=job.image_sha256,
                data_class=job.data_class.value,
                image=job.image,
                status=JobStatus.PENDING.value,
                attempts=0,
                created_at=now,
                updated_at=now,
            )
            .returning(*_VIEW_COLUMNS)
        )
        # READ COMMITTED: nếu một request khác vừa chèn cùng ảnh mà chưa commit, câu INSERT chờ
        # transaction kia kết thúc rồi mới báo vi phạm unique, nên lần đọc lại sau đó thấy được job.
        async with self._engine.begin() as conn:
            return _to_view((await conn.execute(stmt)).one())

    async def _find_active(self, job: NewJob) -> JobView | None:
        stmt = select(*_VIEW_COLUMNS).where(
            _c.client_id == job.owner.client_id,
            _c.subject == job.owner.subject,
            _c.invoice_type == job.invoice_type.value,
            _c.image_sha256 == job.image_sha256,
            # Khớp vị từ của uq_ocr_job_active_image: status <> 'FAILED' AND purged_at IS NULL.
            ~_status_in(_c.status, JobStatus.FAILED),
            _c.purged_at.is_(None),
        )
        async with self._engine.begin() as conn:
            row = (await conn.execute(stmt)).one_or_none()
        return None if row is None else _to_view(row)

    async def get(self, job_id: UUID, owner: Owner) -> JobView | None:
        # Chủ sở hữu nằm trong điều kiện truy vấn: job của người khác và job không tồn tại trông
        # giống hệt nhau với bên gọi (API trả 404 cho cả hai).
        stmt = select(*_VIEW_COLUMNS).where(
            _c.id == job_id,
            _c.client_id == owner.client_id,
            _c.subject == owner.subject,
        )
        async with self._engine.begin() as conn:
            row = (await conn.execute(stmt)).one_or_none()
        return None if row is None else _to_view(row)

    async def claim(self, lease: timedelta) -> ClaimedJob | None:
        now = self._clock.now()
        candidate = _ocr_job.alias("candidate")
        k = candidate.c
        # Nhận được: PENDING chưa hẹn giờ thử lại (locked_until NULL) hoặc đã tới giờ thử lại,
        # hoặc PROCESSING đã hết hạn giữ (worker cũ chết); còn lượt (attempts < MAX_ATTEMPTS).
        # Điều kiện `status IN ('PENDING','PROCESSING')` đứng riêng ở mức AND ngoài cùng để khớp
        # nguyên văn vị từ của partial index ix_ocr_job_claimable: chỉ quét các job còn hoạt động,
        # không quét lịch sử SUCCEEDED/FAILED.
        pick = (
            select(k.id)
            .where(
                _status_in(k.status, JobStatus.PENDING, JobStatus.PROCESSING),
                k.attempts < MAX_ATTEMPTS,
                or_(
                    and_(_status_in(k.status, JobStatus.PENDING), k.locked_until.is_(None)),
                    k.locked_until <= now,
                ),
            )
            .order_by(k.created_at, k.id)
            .limit(1)
            .with_for_update(skip_locked=True)
            .scalar_subquery()
        )
        stmt = (
            update(_ocr_job)
            .where(_c.id == pick)
            .values(
                status=JobStatus.PROCESSING.value,
                attempts=_c.attempts + 1,
                lease_token=self._ids.new_id(),
                locked_until=now + lease,
                updated_at=now,
            )
            .returning(_c.id, _c.lease_token, _c.attempts, _c.invoice_type, _c.image, _c.data_class)
        )
        async with self._engine.begin() as conn:
            row = (await conn.execute(stmt)).one_or_none()
        if row is None:
            return None
        if row.image is None:  # bất biến: ảnh chỉ bị xóa khi job đã kết thúc
            raise RuntimeError(f"Job OCR {row.id} đang chờ xử lý nhưng không còn ảnh")
        return ClaimedJob(
            id=row.id,
            lease_token=row.lease_token,
            attempts=row.attempts,
            invoice_type=InvoiceType(row.invoice_type),
            image=bytes(row.image),
            data_class=DataClass(row.data_class),
        )

    async def complete(self, job: ClaimedJob, done: CompletedJob) -> bool:
        now = self._clock.now()
        return await self._update_held(
            job,
            status=JobStatus.SUCCEEDED.value,
            result=dict(done.result),
            raw_output=done.raw_output,
            extractor_id=done.extractor_id,
            model=done.model,
            model_digest=done.model_digest,
            prompt_version=done.prompt_version,
            fallback_reason=done.fallback_reason,
            completed_at=now,
            updated_at=now,
            **_ENDED,
        )

    async def fail(
        self,
        job: ClaimedJob,
        reason: str,
        raw_output: str | None = None,
        extractor: ExtractorAudit | None = None,
    ) -> bool:
        now = self._clock.now()
        audit: dict[str, object] = {}
        if extractor is not None:
            audit = {
                "extractor_id": extractor.extractor_id,
                "model": extractor.model,
                "model_digest": extractor.model_digest,
                "prompt_version": extractor.prompt_version,
                "fallback_reason": extractor.fallback_reason,
            }
        return await self._update_held(
            job,
            status=JobStatus.FAILED.value,
            failure_reason=reason,
            raw_output=raw_output,
            completed_at=now,
            updated_at=now,
            **audit,
            **_ENDED,
        )

    async def release(self, job: ClaimedJob, retry_after: timedelta) -> bool:
        now = self._clock.now()
        if job.attempts >= MAX_ATTEMPTS:
            # `attempts` của job khớp DB vì token khớp: chỉ `claim` tăng attempts và nó luôn đổi token.
            return await self._update_held(
                job,
                status=JobStatus.FAILED.value,
                failure_reason=FailureReason.EXTRACTORS_UNAVAILABLE.value,
                completed_at=now,
                updated_at=now,
                **_ENDED,
            )
        # Về PENDING; locked_until lúc này là giờ sớm nhất được thử lại (backoff).
        return await self._update_held(
            job,
            status=JobStatus.PENDING.value,
            lease_token=None,
            locked_until=now + retry_after,
            updated_at=now,
        )

    async def _update_held(self, job: ClaimedJob, **values: object) -> bool:
        stmt = update(_ocr_job).where(_held(job)).values(**values)
        async with self._engine.begin() as conn:
            return (await conn.execute(stmt)).rowcount == 1

    async def expire_exhausted(self) -> int:
        now = self._clock.now()
        stmt = (
            update(_ocr_job)
            .where(
                _status_in(_c.status, JobStatus.PROCESSING),
                _c.attempts >= MAX_ATTEMPTS,
                _c.locked_until <= now,
            )
            .values(
                status=JobStatus.FAILED.value,
                failure_reason=FailureReason.ATTEMPTS_EXHAUSTED.value,
                completed_at=now,
                updated_at=now,
                **_ENDED,
            )
        )
        async with self._engine.begin() as conn:
            return (await conn.execute(stmt)).rowcount

    async def purge(self, older_than: timedelta) -> int:
        now = self._clock.now()
        # Chỉ xóa dữ liệu nghiệp vụ (ảnh, kết quả chứa tên/CCCD, nguyên văn model). Giữ trạng thái,
        # hash ảnh, mốc thời gian và cột kiểm toán extractor/model/prompt. purged_at được ghi cùng
        # câu lệnh, nên ck_ocr_job_succeeded_has_result vẫn thỏa khi result về NULL.
        stmt = (
            update(_ocr_job)
            .where(
                _status_in(_c.status, JobStatus.SUCCEEDED, JobStatus.FAILED),
                _c.purged_at.is_(None),
                _c.completed_at <= now - older_than,
            )
            .values(image=null(), result=null(), raw_output=null(), purged_at=now, updated_at=now)
        )
        async with self._engine.begin() as conn:
            return (await conn.execute(stmt)).rowcount
