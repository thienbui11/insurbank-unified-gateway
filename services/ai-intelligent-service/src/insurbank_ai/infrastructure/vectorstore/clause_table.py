"""Bản SQLAlchemy Core của `policy_chunks` (migration 0002) và `clause_embeddings` (migration 0004).

Nguồn sự thật là migration; ở đây chỉ kiểu cột.
"""

from pgvector.sqlalchemy import VECTOR
from sqlalchemy import CHAR, TIMESTAMP, Column, Computed, Date, MetaData, String, Table, Text
from sqlalchemy.dialects.postgresql import TSVECTOR
from sqlalchemy.dialects.postgresql import UUID as PG_UUID

EMBEDDING_DIMENSIONS = 1024
"""Số chiều cố định của cột `clause_embeddings.embedding` (bge-m3)."""

_metadata = MetaData()

policy_chunks = Table(
    "policy_chunks",
    _metadata,
    Column("id", PG_UUID(as_uuid=True), primary_key=True),
    Column("product", String(40), nullable=False),
    Column("product_version", String(40), nullable=False),
    Column("clause_id", String(20), nullable=False),
    Column("title", String(255), nullable=False),
    Column("content", Text, nullable=False),
    Column("content_hash", CHAR(64), nullable=False),
    Column("search_text", Text, nullable=False),
    Column("search_vector", TSVECTOR, Computed("to_tsvector('simple', search_text)", persisted=True)),
    Column("effective_from", Date, nullable=False),
    Column("created_at", TIMESTAMP(timezone=True), nullable=False),
)

clause_embeddings = Table(
    "clause_embeddings",
    _metadata,
    Column("chunk_id", PG_UUID(as_uuid=True), primary_key=True),
    Column("model", String(200), primary_key=True),
    Column("embedding", VECTOR(EMBEDDING_DIMENSIONS), nullable=False),
    Column("created_at", TIMESTAMP(timezone=True), nullable=False),
)
