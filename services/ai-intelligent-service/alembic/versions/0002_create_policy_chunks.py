"""Tạo bảng policy_chunks (kho điều khoản quy tắc bảo hiểm, thiết kế tuần 7 mục 5.3).

Revision ID: 0002
Revises: 0001
Create Date: 2026-12-15
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op
from sqlalchemy.dialects import postgresql

revision: str = "0002"
down_revision: str | None = "0001"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None


def upgrade() -> None:
    # id do ứng dụng sinh (UUIDv7); created_at do ứng dụng truyền từ Clock (không default phía DB).
    op.create_table(
        "policy_chunks",
        sa.Column("id", postgresql.UUID(as_uuid=True), primary_key=True),
        sa.Column("product", sa.String(40), nullable=False),
        sa.Column("product_version", sa.String(40), nullable=False),
        sa.Column("clause_id", sa.String(20), nullable=False),
        sa.Column("title", sa.String(255), nullable=False),
        sa.Column("content", sa.Text(), nullable=False),
        # SHA-256 của title + content: nạp lại cùng hash là không làm gì; khác hash là lỗi.
        sa.Column("content_hash", sa.CHAR(64), nullable=False),
        # Văn bản đã chuẩn hóa (bỏ dấu, chữ thường) do Python tính, cùng hàm với phía câu hỏi.
        # Không dùng extension unaccent: volatility của unaccent() chưa kiểm chứng nên chưa dùng được
        # trong cột sinh; to_tsvector với cấu hình hằng 'simple' là IMMUTABLE.
        sa.Column("search_text", sa.Text(), nullable=False),
        sa.Column(
            "search_vector",
            postgresql.TSVECTOR(),
            sa.Computed("to_tsvector('simple', search_text)", persisted=True),
            nullable=False,
        ),
        sa.Column("effective_from", sa.Date(), nullable=False),
        sa.Column("created_at", sa.TIMESTAMP(timezone=True), nullable=False),
        # Một điều khoản của một phiên bản chỉ tồn tại một lần; đã phát hành là bất biến.
        sa.UniqueConstraint("product_version", "clause_id", name="uq_policy_chunks_version_clause"),
        sa.CheckConstraint("clause_id ~ '^(SK|XE)-[0-9]+\\.[0-9]+$'", name="ck_policy_chunks_clause_id"),
        sa.CheckConstraint("content_hash ~ '^[0-9a-f]{64}$'", name="ck_policy_chunks_content_hash"),
        # Tiền tố mã điều khoản (SK/XE) phải khớp tiền tố phiên bản (SK-2026.1 / XE-2026.1).
        sa.CheckConstraint(
            "split_part(clause_id, '-', 1) = split_part(product_version, '-', 1)",
            name="ck_policy_chunks_prefix_matches_version",
        ),
        sa.CheckConstraint("title <> '' AND content <> ''", name="ck_policy_chunks_not_empty"),
    )
    op.create_index(
        "ix_policy_chunks_search_vector", "policy_chunks", ["search_vector"], postgresql_using="gin"
    )


def downgrade() -> None:
    op.drop_index("ix_policy_chunks_search_vector", table_name="policy_chunks")
    op.drop_table("policy_chunks")
