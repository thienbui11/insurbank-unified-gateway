"""Đọc lỗi ràng buộc từ PostgreSQL (asyncpg) qua SQLAlchemy."""

from sqlalchemy.exc import IntegrityError


def violated_constraint(error: IntegrityError) -> str | None:
    """Tên ràng buộc bị vi phạm, lấy từ lỗi asyncpg gốc (nằm trong chuỗi `__cause__` của `orig`)."""
    cause: BaseException | None = error.orig
    while cause is not None:
        name = getattr(cause, "constraint_name", None)
        if isinstance(name, str):
            return name
        cause = cause.__cause__
    return None
