"""FastAPI application factory. Router nghiệp vụ được thêm từ Tuần 5."""

from fastapi import FastAPI

from insurbank_ai import __version__
from insurbank_ai.core.config import get_settings


def create_app() -> FastAPI:
    settings = get_settings()
    app = FastAPI(title="InsurBank AI Intelligent Service", version=__version__)

    @app.get("/health", tags=["ops"])
    async def health() -> dict[str, str]:
        return {"status": "UP", "service": settings.app_name, "version": __version__}

    return app


app = create_app()
