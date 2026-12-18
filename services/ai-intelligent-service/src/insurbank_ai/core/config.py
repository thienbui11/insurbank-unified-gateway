"""Cấu hình đọc từ biến môi trường. Không hard-code API key."""

from enum import StrEnum
from functools import lru_cache
from pathlib import Path

from pydantic import SecretStr
from pydantic_settings import BaseSettings, SettingsConfigDict


class VisionProvider(StrEnum):
    GEMINI = "gemini"
    OLLAMA = "ollama"
    FAKE = "fake"


class ChatProvider(StrEnum):
    """LLM văn bản cho thẩm định (tuần 8). `fake`: không gọi LLM, mọi hồ sơ sang người duyệt."""

    GEMINI = "gemini"
    OLLAMA = "ollama"
    FAKE = "fake"


class ClauseRetrieval(StrEnum):
    """Cách tra điều khoản cho thẩm định (thiết kế tuần 8, mục 13). `hybrid` cần vector đã tính sẵn
    (`python -m insurbank_ai.embed_clauses`) và Ollama có model embedding; thiếu thì tự về từ vựng."""

    LEXICAL = "lexical"
    HYBRID = "hybrid"


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", env_file_encoding="utf-8", extra="ignore")

    app_name: str = "ai-intelligent-service"
    environment: str = "local"

    # Vision LLM (ADR-0009)
    vision_provider: VisionProvider = VisionProvider.FAKE
    gemini_api_key: SecretStr | None = None
    gemini_model: str = "gemini-2.5-flash"
    ollama_base_url: str = "http://localhost:11434"
    gemini_timeout_seconds: float = 60
    gemini_thinking: bool = False
    """Mặc định tắt; đổi sau khi đo ở Task 12."""
    ollama_vision_model: str = "qwen3-vl:8b-instruct"
    ollama_vision_digest: str | None = None
    ollama_timeout_seconds: float = 120
    ollama_num_predict: int = 2048

    # LLM văn bản cho thẩm định bồi thường (thiết kế tuần 8, mục 7). Gemini dùng chung khóa, model,
    # timeout và cờ thinking với vision.
    chat_provider: ChatProvider = ChatProvider.FAKE
    ollama_chat_model: str = "qwen3-vl:4b-instruct"
    """Model instruct đã có sẵn ở máy dev; đổi bằng `OLLAMA_CHAT_MODEL` (không dùng model thinking)."""
    ollama_chat_digest: str | None = None
    ollama_chat_num_predict: int = 2048
    claim_audit_timeout_seconds: float = 90
    """Trần thời gian cả bước LLM (gồm dự phòng); quá trần thì hồ sơ sang người duyệt."""
    price_reference_path: Path = Path("../../mock-data/price_reference.csv")
    """Bảng giá tham chiếu (mã danh mục, đơn giá, đơn vị). Tương đối với thư mục chạy service như
    `prompts_dir`; thiếu file thì service không khởi động (thẩm định không có danh sách mã đóng)."""

    # Tra cứu điều khoản (thiết kế tuần 8, mục 13). Embedding chỉ chạy Ollama local.
    clause_retrieval: ClauseRetrieval = ClauseRetrieval.LEXICAL
    ollama_embed_model: str = "bge-m3"
    """Model phải ra vector 1024 chiều (cột `clause_embeddings.embedding`); đổi model là bộ vector mới."""
    ollama_embed_timeout_seconds: float = 5
    """Ngắn có chủ ý: tra cứu nằm ngoài trần thời gian LLM và gọi một lần cho mỗi câu hỏi; quá giờ thì
    câu hỏi đó chỉ tra bằng từ vựng."""

    # OCR hóa đơn
    prompts_dir: Path = Path("prompts")
    einvoice_registry_path: Path | None = None
    confidence_dir: Path | None = None
    """None = dùng thư mục resource đóng gói cùng ứng dụng."""
    ocr_worker_concurrency: int = 1
    ocr_max_image_bytes: int = 5_242_880
    ocr_result_retention_days: int = 7

    # Bảo mật
    jwt_issuer_uri: str = "http://localhost:9000/realms/insurbank"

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
