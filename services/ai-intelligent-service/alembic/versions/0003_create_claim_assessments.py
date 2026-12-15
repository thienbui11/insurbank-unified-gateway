"""Tạo bảng claim_assessments (kết quả thẩm định bồi thường, thiết kế tuần 8 mục 12).

Mỗi dòng là một đề xuất của AI cho một yêu cầu `POST /v1/claims/assess`. Cột truy vấn được (quyết định,
ba số tiền, điểm, vết model/prompt) tách ra để kiểm toán bằng SQL; toàn bộ lý do nằm trong `result`.

Revision ID: 0003
Revises: 0002
Create Date: 2026-12-16
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision: str = "0003"
down_revision: str | None = "0002"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    # id do ứng dụng sinh (UUIDv7); created_at do ứng dụng truyền từ Clock (không default phía DB).
    op.create_table(
        "claim_assessments",
        sa.Column("id", postgresql.UUID(as_uuid=True), primary_key=True),
        # Chủ sở hữu = cặp (azp hoặc sub, sub) của JWT, như ocr_job.
        sa.Column("client_id", sa.String(255), nullable=False),
        sa.Column("subject", sa.String(255), nullable=False),
        sa.Column("idempotency_key", sa.String(128), nullable=False),
        sa.Column("request_hash", sa.CHAR(64), nullable=False),
        sa.Column("claim_id", sa.String(64), nullable=False),
        sa.Column(
            "ocr_job_id",
            postgresql.UUID(as_uuid=True),
            sa.ForeignKey("ocr_job.id", name="fk_claim_assessments_ocr_job"),
            nullable=False,
        ),
        sa.Column("product_version", sa.String(40), nullable=False),
        sa.Column("decision", sa.String(20), nullable=False),
        # NULL = chưa có số (ảnh không đọc chắc tiền, LLM lỗi, hoặc giữ lại chờ xác minh điều kiện).
        sa.Column("claimed_amount", sa.Numeric(19, 2), nullable=True),
        sa.Column("covered_amount", sa.Numeric(19, 2), nullable=True),
        sa.Column("approved_amount", sa.Numeric(19, 2), nullable=True),
        sa.Column("currency", sa.CHAR(3), nullable=False),
        sa.Column("fraud_score", sa.SmallInteger(), nullable=True),
        sa.Column("audit_status", sa.String(20), nullable=False),
        sa.Column("model", sa.String(200), nullable=True),
        sa.Column("prompt_version", sa.String(60), nullable=True),
        sa.Column("result", postgresql.JSONB(), nullable=False),
        sa.Column("created_at", sa.TIMESTAMP(timezone=True), nullable=False),
        # Idempotency: một khóa của một chủ sở hữu chỉ có một bản ghi, kể cả khi hai request chạy song song.
        sa.UniqueConstraint(
            "client_id", "subject", "idempotency_key", name="uq_claim_assessments_idempotency"
        ),
        sa.CheckConstraint(
            "decision IN ('APPROVE','PARTIAL','REJECT','MANUAL_REVIEW','SIU_REFERRAL')",
            name="ck_claim_assessments_decision",
        ),
        sa.CheckConstraint(
            "audit_status IN ('ACCEPTED','REJECTED','UNAVAILABLE','SKIPPED')",
            name="ck_claim_assessments_audit_status",
        ),
        sa.CheckConstraint(
            "(claimed_amount IS NULL OR claimed_amount >= 0)"
            " AND (covered_amount IS NULL OR covered_amount >= 0)"
            " AND (approved_amount IS NULL OR approved_amount >= 0)",
            name="ck_claim_assessments_amounts_non_negative",
        ),
        # Bất biến tiền của ADR-0010, kiểm lần nữa ở DB: 0 ≤ approved ≤ covered ≤ claimed.
        sa.CheckConstraint(
            "(approved_amount IS NULL OR covered_amount IS NULL OR approved_amount <= covered_amount)"
            " AND (covered_amount IS NULL OR claimed_amount IS NULL OR covered_amount <= claimed_amount)",
            name="ck_claim_assessments_amount_order",
        ),
        sa.CheckConstraint(
            "fraud_score IS NULL OR fraud_score BETWEEN 0 AND 100", name="ck_claim_assessments_fraud_score"
        ),
        sa.CheckConstraint("currency ~ '^[A-Z]{3}$'", name="ck_claim_assessments_currency"),
        sa.CheckConstraint("request_hash ~ '^[0-9a-f]{64}$'", name="ck_claim_assessments_request_hash"),
        sa.CheckConstraint(
            "char_length(idempotency_key) BETWEEN 8 AND 128", name="ck_claim_assessments_idempotency_key"
        ),
        sa.CheckConstraint("jsonb_typeof(result) = 'object'", name="ck_claim_assessments_result_object"),
    )


def downgrade() -> None:
    op.drop_table("claim_assessments")
