"""Cấu hình log: structlog render JSON, gộp contextvars (`correlation_id`) vào mọi dòng.

Code của service dùng `logging` chuẩn (`logger.info("... %s", x)`); `ProcessorFormatter` của structlog
định dạng cả các dòng đó, nên log của adapter, use case và thư viện đều mang `correlation_id` nếu
request đang có. Không bao giờ log ảnh, nội dung hóa đơn hay token: quy tắc nằm ở chỗ gọi log.
Gọi một lần trong lifespan, không gọi lúc import (để test giữ cấu hình log của pytest).
"""

import logging

import structlog
from structlog.typing import Processor


def configure_logging(level: int = logging.INFO) -> None:
    shared: list[Processor] = [
        structlog.contextvars.merge_contextvars,
        structlog.stdlib.add_log_level,
        structlog.stdlib.add_logger_name,
        structlog.processors.TimeStamper(fmt="iso", utc=True),
    ]
    structlog.configure(
        processors=[*shared, structlog.stdlib.ProcessorFormatter.wrap_for_formatter],
        logger_factory=structlog.stdlib.LoggerFactory(),
        wrapper_class=structlog.stdlib.BoundLogger,
        cache_logger_on_first_use=True,
    )
    formatter = structlog.stdlib.ProcessorFormatter(
        foreign_pre_chain=shared,
        processors=[
            structlog.stdlib.ProcessorFormatter.remove_processors_meta,
            structlog.processors.format_exc_info,
            structlog.processors.JSONRenderer(ensure_ascii=False),
        ],
    )
    handler = logging.StreamHandler()
    handler.setFormatter(formatter)
    root = logging.getLogger()
    root.handlers = [handler]
    root.setLevel(level)
