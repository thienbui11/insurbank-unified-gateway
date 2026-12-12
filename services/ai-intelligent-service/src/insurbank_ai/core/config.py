"""Cấu hình đọc từ biến môi trường. Không hard-code API key."""

from enum import StrEnum
from functools import lru_cache

from pydantic import SecretStr
from pydantic_settings import BaseSettings, SettingsConfigDict


class VisionProvider(StrEnum):
    GEMINI = "gemini"
    OLLAMA = "ollama"
    FAKE = "fake"


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", env_file_encoding="utf-8", extra="ignore")

    app_name: str = "ai-intelligent-service"
    environment: str = "local"

    # Vision LLM (ADR-0009)
    vision_provider: VisionProvider = VisionProvider.FAKE
    gemini_api_key: SecretStr | None = None
    gemini_model: str = "gemini-2.5-flash"
    ollama_base_url: str = "http://localhost:11434"
    ollama_vision_model: str = "qwen2.5vl:7b"

    # Hạ tầng
    database_url: str = "postgresql+asyncpg://ai_app:change-me-ai@localhost:5435/ai_db"
    kafka_bootstrap_servers: str = "localhost:9092"
    schema_registry_url: str = "http://localhost:8085"

    # Fraud Score (ADR-0010, giả định GĐ-8)
    fraud_manual_review_from: int = 30
    fraud_siu_referral_from: int = 60
    fraud_llm_max_points: int = 10


@lru_cache
def get_settings() -> Settings:
    return Settings()
