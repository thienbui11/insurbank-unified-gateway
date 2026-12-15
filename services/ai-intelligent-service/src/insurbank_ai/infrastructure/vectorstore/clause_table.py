"""Bản SQLAlchemy Core của bảng `policy_chunks` (nguồn sự thật là migration 0002; ở đây chỉ kiểu cột)."""

from sqlalchemy import CHAR, TIMESTAMP, Column, Computed, Date, MetaData, String, Table, Text
from sqlalchemy.dialects.postgresql import TSVECTOR
from sqlalchemy.dialects.postgresql import UUID as PG_UUID

policy_chunks = Table(
    "policy_chunks",
    MetaData(),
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
