"""Tạo bảng ocr_job (job OCR bất đồng bộ, thiết kế mục 5.7).

Revision ID: 0001
Revises:
Create Date: 2026-12-11
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision: str = "0001"
down_revision: str | None = None
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None

# Ảnh tối đa 5 MB (khớp ocr_max_image_bytes); về NULL khi job kết thúc.
_MAX_IMAGE_BYTES = 5_242_880


def upgrade() -> None:
    # id do ứng dụng sinh (UUIDv7 qua IdGenerator), không có default phía DB.
    # Thời điểm do ứng dụng truyền từ Clock, nên cũng không có default phía DB.
    op.create_table(
        "ocr_job",
        sa.Column("id", postgresql.UUID(as_uuid=True), primary_key=True),
        # Chủ sở hữu job là cặp (client_id, subject) lấy từ JWT (azp, sub).
        sa.Column("client_id", sa.String(255), nullable=False),
        sa.Column("subject", sa.String(255), nullable=False),
        sa.Column("invoice_type", sa.String(40), nullable=False),
        sa.Column("image_sha256", sa.CHAR(64), nullable=False),
        sa.Column("data_class", sa.String(20), nullable=False),
        sa.Column("image", postgresql.BYTEA(), nullable=True),
        sa.Column("status", sa.String(20), nullable=False),
        sa.Column("attempts", sa.Integer(), nullable=False, server_default="0"),
        # Hạn giữ khi PROCESSING; thời điểm sớm nhất được thử lại khi PENDING.
        sa.Column("lease_token", postgresql.UUID(as_uuid=True), nullable=True),
        sa.Column("locked_until", sa.TIMESTAMP(timezone=True), nullable=True),
        sa.Column("failure_reason", sa.String(60), nullable=True),
        sa.Column("result", postgresql.JSONB(), nullable=True),
        sa.Column("raw_output", sa.Text(), nullable=True),
        # Cột kiểm toán: giữ lại kể cả sau khi dọn dữ liệu.
        sa.Column("extractor_id", sa.String(60), nullable=True),
        sa.Column("model", sa.String(120), nullable=True),
        sa.Column("model_digest", sa.String(120), nullable=True),
        sa.Column("prompt_version", sa.String(60), nullable=True),
        sa.Column("fallback_reason", sa.String(120), nullable=True),
        sa.Column("created_at", sa.TIMESTAMP(timezone=True), nullable=False),
        sa.Column("updated_at", sa.TIMESTAMP(timezone=True), nullable=False),
        sa.Column("completed_at", sa.TIMESTAMP(timezone=True), nullable=True),
        sa.Column("purged_at", sa.TIMESTAMP(timezone=True), nullable=True),
        sa.CheckConstraint(
            "status IN ('PENDING','PROCESSING','SUCCEEDED','FAILED')", name="ck_ocr_job_status"
        ),
        sa.CheckConstraint(
            "invoice_type IN ('HOSPITAL','GARAGE','REPAIR_SLIP_HANDWRITTEN')",
            name="ck_ocr_job_invoice_type",
        ),
        sa.CheckConstraint("data_class IN ('SYNTHETIC','UNMARKED')", name="ck_ocr_job_data_class"),
        sa.CheckConstraint("attempts BETWEEN 0 AND 3", name="ck_ocr_job_attempts"),
        sa.CheckConstraint(
            "status <> 'FAILED' OR failure_reason IS NOT NULL", name="ck_ocr_job_failed_has_reason"
        ),
        # Job đã dọn dữ liệu (purged_at) được phép không còn result.
        sa.CheckConstraint(
            "status <> 'SUCCEEDED' OR result IS NOT NULL OR purged_at IS NOT NULL",
            name="ck_ocr_job_succeeded_has_result",
        ),
        sa.CheckConstraint(
            f"image IS NULL OR octet_length(image) <= {_MAX_IMAGE_BYTES}", name="ck_ocr_job_image_size"
        ),
    )
    # Chống tạo job trùng (cùng ý tưởng uq_payment_active_per_installment): job FAILED hoặc đã dọn
    # không chặn gửi lại cùng ảnh.
    op.create_index(
        "uq_ocr_job_active_image",
        "ocr_job",
        ["client_id", "subject", "invoice_type", "image_sha256"],
        unique=True,
        postgresql_where=sa.text("status <> 'FAILED' AND purged_at IS NULL"),
    )
    # Phục vụ truy vấn nhận job: FOR UPDATE SKIP LOCKED theo created_at.
    op.create_index(
        "ix_ocr_job_claimable",
        "ocr_job",
        ["status", "locked_until", "created_at"],
        postgresql_where=sa.text("status IN ('PENDING','PROCESSING')"),
    )


def downgrade() -> None:
    op.drop_index("ix_ocr_job_claimable", table_name="ocr_job")
    op.drop_index("uq_ocr_job_active_image", table_name="ocr_job")
    op.drop_table("ocr_job")
