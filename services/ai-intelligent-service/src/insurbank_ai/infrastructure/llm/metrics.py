"""Số liệu Prometheus của lời gọi model (thiết kế giám sát tuần 11, mục 4.3).

Tên số liệu và giá trị nhãn là hợp đồng với `infra/observability` (ADR-0018): đổi ở đây thì sửa dashboard
cùng PR, `test_monitoring_contract.py` kiểm. Nhãn chỉ nhận giá trị từ các tập đóng dưới đây, không có tên
model, mã job hay nội dung hóa đơn.
"""

import logging
from enum import StrEnum
from typing import Final

from prometheus_client import CollectorRegistry, Counter, Histogram

from insurbank_ai.application.ports.usage import TokenUsage
from insurbank_ai.infrastructure.llm.fallback import FALLBACK_REASONS

logger = logging.getLogger(__name__)

_BUCKETS: Final = (1, 2, 5, 10, 20, 30, 60, 90, 120, 300, 600, 900, 1200)
"""Giây. Gemini trả lời trong vài giây, Ollama trên CPU đọc một ảnh hết khoảng 10 phút."""


class Operation(StrEnum):
    VISION = "vision"
    CHAT = "chat"


class Provider(StrEnum):
    GEMINI = "gemini"
    OLLAMA = "ollama"


class CallOutcome(StrEnum):
    OK = "ok"
    UNAVAILABLE = "unavailable"
    """Model không trả lời: hết hạn mức, quá giờ, mất kết nối, chưa sẵn sàng."""
    UNPARSEABLE = "unparseable"
    """Model trả lời nhưng đầu ra không dùng được."""
    CANCELLED = "cancelled"
    """Bên gọi thôi chờ: quá trần `CLAIM_AUDIT_TIMEOUT_SECONDS`, hoặc service đang tắt."""
    ERROR = "error"
    """Lỗi không lường trước."""


class LlmMetrics:
    """Hai hàm ghi không bao giờ ném lỗi: đo hỏng không được làm hỏng một lần đọc hóa đơn đã xong."""

    def __init__(self, registry: CollectorRegistry) -> None:
        self._duration = Histogram(
            "ai_llm_request_duration_seconds",
            "Time spent in one call to a model, by result",
            ["operation", "provider", "outcome"],
            registry=registry,
            buckets=_BUCKETS,
        )
        self._fallbacks = Counter(
            "ai_llm_fallbacks",
            "Switches from the primary model to the local one",
            ["operation", "reason"],
            registry=registry,
        )
        self._tokens = Counter(
            "ai_llm_tokens",
            "Tokens reported by the model",
            ["operation", "provider", "kind"],
            registry=registry,
        )
        # Tạo sẵn mọi chuỗi bằng 0: `increase()` cần thấy số 0 trước lần tăng đầu tiên.
        for operation in Operation:
            for reason in FALLBACK_REASONS:
                self._fallbacks.labels(operation, reason)
            for provider in Provider:
                for outcome in CallOutcome:
                    self._duration.labels(operation, provider, outcome)
                for kind in ("input", "output"):
                    self._tokens.labels(operation, provider, kind)

    def record_call(
        self,
        operation: Operation,
        provider: Provider,
        outcome: CallOutcome,
        seconds: float,
        usage: TokenUsage | None,
    ) -> None:
        try:
            self._duration.labels(operation, provider, outcome).observe(seconds)
            if usage is None:
                return
            if usage.input_tokens is not None:
                self._tokens.labels(operation, provider, "input").inc(usage.input_tokens)
            if usage.output_tokens is not None:
                self._tokens.labels(operation, provider, "output").inc(usage.output_tokens)
        except Exception as exc:
            logger.warning("Không ghi được số liệu lời gọi model (%s)", type(exc).__name__)

    def record_fallback(self, operation: Operation, reason: str) -> None:
        try:
            self._fallbacks.labels(operation, reason).inc()
        except Exception as exc:
            logger.warning("Không ghi được số liệu chuyển model (%s)", type(exc).__name__)
