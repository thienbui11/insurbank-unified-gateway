"""Tạo bảng clause_embeddings (vector điều khoản cho tìm kiếm lai, thiết kế tuần 8 mục 13).

Revision ID: 0004
Revises: 0003
Create Date: 2026-12-16
"""

from collections.abc import Sequence

import sqlalchemy as sa
from alembic import op
from pgvector.sqlalchemy import VECTOR
from sqlalchemy.dialects import postgresql

revision: str = "0004"
down_revision: str | None = "0003"
branch_labels: str | Sequence[str] | None = None
depends_on: str | Sequence[str] | None = None

EMBEDDING_DIMENSIONS = 1024
"""Số chiều của bge-m3. Model khác số chiều cần migration mới (cột vector có số chiều cố định)."""


def upgrade() -> None:
    # Ở môi trường local, initdb đã tạo extension bằng superuser; IF NOT EXISTS thì không cần quyền
    # tạo extension khi nó đã có. Downgrade không xóa extension vì có thể có đối tượng khác dùng chung.
    op.execute("CREATE EXTENSION IF NOT EXISTS vector")
    op.create_table(
        "clause_embeddings",
        sa.Column("chunk_id", postgresql.UUID(as_uuid=True), nullable=False),
        # Vector chỉ so được với vector của cùng model: model là một phần của khóa và của bộ lọc.
        sa.Column("model", sa.String(200), nullable=False),
        sa.Column("embedding", VECTOR(EMBEDDING_DIMENSIONS), nullable=False),
        sa.Column("created_at", sa.TIMESTAMP(timezone=True), nullable=False),
        sa.PrimaryKeyConstraint("chunk_id", "model", name="pk_clause_embeddings"),
        # Điều khoản bất biến và không bị xóa, nên không cần ON DELETE CASCADE.
        sa.ForeignKeyConstraint(["chunk_id"], ["policy_chunks.id"], name="fk_clause_embeddings_chunk"),
        sa.CheckConstraint("model <> ''", name="ck_clause_embeddings_model"),
    )
    # Không có chỉ mục ANN (HNSW/IVFFlat): mỗi phiên bản quy tắc chỉ vài chục điều khoản, quét tuần tự
    # là chính xác và đủ nhanh; HNSW chỉ đáng khi lên hàng chục nghìn đoạn, và nó đổi độ chính xác lấy
    # tốc độ.


def downgrade() -> None:
    op.drop_table("clause_embeddings")
