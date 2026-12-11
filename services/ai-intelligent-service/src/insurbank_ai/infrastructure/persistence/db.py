"""Engine SQLAlchemy async cho `ai_db`.

Mỗi thao tác repository mở một transaction ngắn riêng (`engine.begin()`), không giữ kết nối qua
lần gọi model. Isolation mặc định của PostgreSQL (READ COMMITTED), như quy ước của repo.
"""

from sqlalchemy.ext.asyncio import AsyncEngine, create_async_engine


def create_db_engine(database_url: str) -> AsyncEngine:
    # pool_pre_ping: bỏ kết nối đã chết (Postgres khởi động lại) thay vì lỗi ở lần dùng đầu tiên.
    return create_async_engine(database_url, pool_pre_ping=True)
