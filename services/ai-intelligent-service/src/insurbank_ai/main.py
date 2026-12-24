"""FastAPI application factory và composition root của AI Service.

Lifespan dựng mọi adapter một lần: engine `ai_db`, `httpx.AsyncClient` (Ollama theo `base_url`, Gemini
gọi URL tuyệt đối nên dùng chung client), chuỗi extractor + `check_ready()`, bảng độ tin cậy, sổ HĐĐT,
bộ kiểm JWT, bảng giá tham chiếu, bộ tra cứu điều khoản (`CLAUSE_RETRIEVAL`) và bộ thẩm định (LLM chat +
`check_ready()`); rồi chạy worker OCR và
vòng dọn dữ liệu. Khi tắt: dừng worker (chờ job đang chạy), rồi
đóng client và engine.
"""

import logging
import re
import uuid
from collections.abc import AsyncIterator, Awaitable, Callable
from contextlib import asynccontextmanager
from datetime import timedelta
from pathlib import Path
from typing import Final

import httpx
import structlog
from fastapi import FastAPI, Request, Response
from prometheus_client import (
    CONTENT_TYPE_LATEST,
    CollectorRegistry,
    GCCollector,
    PlatformCollector,
    ProcessCollector,
    generate_latest,
)
from sqlalchemy.ext.asyncio import AsyncEngine

from insurbank_ai import __version__
from insurbank_ai.api.v1 import claims, ocr
from insurbank_ai.api.v1.auth import JwksKeySource, JwtVerifier
from insurbank_ai.api.v1.problems import install_problem_handlers, internal_error_response
from insurbank_ai.application.claim.assess_claim import AssessClaim
from insurbank_ai.application.claim.submit_assessment import SubmitClaimAssessment
from insurbank_ai.application.ocr.confidence_table import load_tables
from insurbank_ai.application.ocr.process_job import ProcessOcrJob
from insurbank_ai.application.ocr.submit_job import SubmitOcrJob
from insurbank_ai.application.ports.claim_audit import ClaimAuditPort
from insurbank_ai.application.ports.clauses import ClauseRetrieverPort
from insurbank_ai.application.ports.vision import VisionExtractorPort
from insurbank_ai.core.config import ChatProvider, ClauseRetrieval, Settings, VisionProvider, get_settings
from insurbank_ai.core.logging import configure_logging
from insurbank_ai.domain.claim.catalog import PriceCatalog, parse_price_catalog
from insurbank_ai.infrastructure.einvoice.json_registry import JsonEInvoiceRegistry
from insurbank_ai.infrastructure.fakes.fake_vision_extractor import FakeVisionExtractor
from insurbank_ai.infrastructure.fakes.unavailable_claim_auditor import UnavailableClaimAuditor
from insurbank_ai.infrastructure.llm.factory import build_claim_auditor, build_vision_extractor
from insurbank_ai.infrastructure.llm.metrics import LlmMetrics
from insurbank_ai.infrastructure.ocr_worker import OcrWorker
from insurbank_ai.infrastructure.persistence.claim_assessment_repository import (
    PostgresClaimAssessmentRepository,
)
from insurbank_ai.infrastructure.persistence.db import create_db_engine
from insurbank_ai.infrastructure.persistence.ocr_job_repository import PostgresOcrJobRepository
from insurbank_ai.infrastructure.system import SystemClock, UuidV7Generator
from insurbank_ai.infrastructure.vectorstore.embedding_store import PostgresClauseEmbeddingStore
from insurbank_ai.infrastructure.vectorstore.factory import build_clause_retriever

logger = logging.getLogger(__name__)

OCR_BACKOFF: Final = (timedelta(seconds=30), timedelta(seconds=120))
"""Chờ trước lần thử lại thứ 2 và thứ 3 khi mọi extractor đều không trả lời (thiết kế 5.7)."""
LEASE_MARGIN: Final = timedelta(seconds=60)
"""Phần dư cho parse, kiểm tra, tra cứu HĐĐT và hai lần ghi DB ngoài thời gian gọi model."""
CONFIDENCE_RESOURCE_DIR: Final = Path(__file__).parent / "resources" / "confidence"
_JWKS_TIMEOUT_SECONDS: Final = 5.0
_CORRELATION_HEADER: Final = "X-Correlation-Id"
_CORRELATION_PATTERN: Final = re.compile(r"[A-Za-z0-9._-]{1,64}")


def ocr_lease(settings: Settings) -> timedelta:
    """Hạn giữ job phải dài hơn cả chuỗi Gemini rồi Ollama, nếu không job đang chạy sẽ bị nhận lại."""
    return timedelta(seconds=settings.gemini_timeout_seconds + settings.ollama_timeout_seconds) + LEASE_MARGIN


async def _build_extractor(
    settings: Settings, client: httpx.AsyncClient, metrics: LlmMetrics
) -> VisionExtractorPort:
    if settings.vision_provider is VisionProvider.FAKE:
        # Chỉ cho test/dev: không có bảng đáp án nên mọi job sẽ hết lượt và FAILED. Không gọi model nào.
        logger.warning("VISION_PROVIDER=fake: extractor giả không có đáp án, job OCR sẽ không thành công")
        return FakeVisionExtractor({})
    extractor = build_vision_extractor(settings, client, metrics)
    # OllamaModelRejected (model có thinking, lệch digest ghim) làm khởi động thất bại: có chủ ý.
    await extractor.check_ready()
    return extractor


async def _build_auditor(
    settings: Settings, client: httpx.AsyncClient, metrics: LlmMetrics
) -> ClaimAuditPort:
    if settings.chat_provider is ChatProvider.FAKE:
        # Không gọi LLM: mọi hồ sơ cần phân loại dòng sang người duyệt, không có số tiền đề xuất.
        logger.warning("CHAT_PROVIDER=fake: không gọi LLM, mọi hồ sơ có số tiền sẽ sang người duyệt")
        return UnavailableClaimAuditor()
    auditor = build_claim_auditor(settings, client, metrics)
    # Như vision: model Ollama bị từ chối (thinking, lệch digest ghim) thì service không khởi động.
    await auditor.check_ready()
    return auditor


async def build_retriever(
    settings: Settings, engine: AsyncEngine, client: httpx.AsyncClient
) -> ClauseRetrieverPort:
    """Bật `hybrid` mà điều khoản thiếu vector thì vẫn khởi động (nhánh vector chỉ thiếu ứng viên),
    nhưng cảnh báo: nếu không, tìm kiếm lai âm thầm thành tìm kiếm từ vựng."""
    retriever = build_clause_retriever(settings, engine, client)
    if settings.clause_retrieval is ClauseRetrieval.HYBRID:
        model = settings.ollama_embed_model
        missing = len(await PostgresClauseEmbeddingStore(engine, SystemClock()).pending(model))
        if missing:
            logger.warning(
                "%d điều khoản chưa có vector của %s: chạy `python -m insurbank_ai.embed_clauses`",
                missing,
                model,
            )
    return retriever


def _load_catalog(settings: Settings) -> PriceCatalog:
    """Thiếu file thì `FileNotFoundError`, service không khởi động: thẩm định cần danh sách mã đóng."""
    return parse_price_catalog(settings.price_reference_path.read_text(encoding="utf-8"))


@asynccontextmanager
async def _lifespan(app: FastAPI) -> AsyncIterator[None]:
    configure_logging()
    settings: Settings = app.state.settings
    metrics: LlmMetrics = app.state.llm_metrics
    engine = create_db_engine(settings.database_url)
    vision_http = httpx.AsyncClient(base_url=settings.ollama_base_url)
    auth_http = httpx.AsyncClient(timeout=_JWKS_TIMEOUT_SECONDS)
    try:
        catalog = _load_catalog(settings)
        clock = SystemClock()
        ids = UuidV7Generator(clock)
        repo = PostgresOcrJobRepository(engine, clock, ids)
        process = ProcessOcrJob(
            repo,
            await _build_extractor(settings, vision_http, metrics),
            JsonEInvoiceRegistry(settings.einvoice_registry_path),
            load_tables(settings.confidence_dir or CONFIDENCE_RESOURCE_DIR),
            lease=ocr_lease(settings),
            backoff=OCR_BACKOFF,
        )
        app.state.ocr_job_repository = repo
        app.state.submit_ocr_job = SubmitOcrJob(repo, settings.ocr_max_image_bytes)
        assessments = PostgresClaimAssessmentRepository(engine, clock, ids)
        assess = AssessClaim(
            await build_retriever(settings, engine, vision_http),
            await _build_auditor(settings, vision_http, metrics),
            catalog,
            audit_timeout=settings.claim_audit_timeout_seconds,
        )
        app.state.claim_assessment_repository = assessments
        app.state.submit_claim_assessment = SubmitClaimAssessment(repo, assessments, assess)
        app.state.jwt_verifier = JwtVerifier(
            settings.jwt_issuer_uri, JwksKeySource(settings.jwt_issuer_uri, auth_http)
        )
        worker = OcrWorker(
            process,
            repo,
            settings.ocr_worker_concurrency,
            retention=timedelta(days=settings.ocr_result_retention_days),
        )
        worker.start()
        try:
            yield
        finally:
            await worker.stop()
    finally:
        await vision_http.aclose()
        await auth_http.aclose()
        await engine.dispose()


async def _correlation_and_errors(
    request: Request, call_next: Callable[[Request], Awaitable[Response]]
) -> Response:
    """Gắn `correlation_id` (từ `X-Correlation-Id` nếu hợp lệ, không thì sinh mới) vào contextvars
    của structlog và vào response. Đây cũng là chốt lỗi cuối: lỗi không lường trước thành 500
    problem, chỉ log loại lỗi (message có thể chứa tham số SQL hoặc nội dung hóa đơn)."""
    incoming = request.headers.get(_CORRELATION_HEADER)
    # Giá trị client gửi chỉ được dùng khi đúng dạng an toàn: chặn chèn ký tự lạ vào log.
    valid = incoming is not None and _CORRELATION_PATTERN.fullmatch(incoming) is not None
    correlation_id = incoming if valid and incoming is not None else uuid.uuid4().hex
    structlog.contextvars.clear_contextvars()
    structlog.contextvars.bind_contextvars(correlation_id=correlation_id)
    try:
        response = await call_next(request)
    except Exception as exc:
        logger.error("Lỗi không lường trước khi xử lý request (%s)", type(exc).__name__)
        response = internal_error_response()
    response.headers[_CORRELATION_HEADER] = correlation_id
    return response


def _create_registry() -> CollectorRegistry:
    """Mỗi ứng dụng một registry: registry toàn cục báo trùng tên khi test tạo ứng dụng thứ hai.

    `ProcessCollector` đọc `/proc` nên trên Windows không cho số liệu nào, kể cả
    `process_start_time_seconds`.
    """
    registry = CollectorRegistry()
    ProcessCollector(registry=registry)
    PlatformCollector(registry=registry)
    GCCollector(registry=registry)
    return registry


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or get_settings()
    app = FastAPI(title="InsurBank AI Intelligent Service", version=__version__, lifespan=_lifespan)
    app.state.settings = settings
    registry = _create_registry()
    app.state.llm_metrics = LlmMetrics(registry)
    install_problem_handlers(app)
    app.middleware("http")(_correlation_and_errors)
    app.include_router(ocr.router)
    app.include_router(claims.router)

    @app.get("/health", tags=["ops"])
    async def health() -> dict[str, str]:
        return {"status": "UP", "service": settings.app_name, "version": __version__}

    @app.get("/metrics", tags=["ops"])
    async def metrics() -> Response:
        """Cho Prometheus, không cần token như `/health`: chỉ có số đếm, không có dữ liệu hồ sơ. Khi triển
        khai thật phải chặn cổng này với bên ngoài bằng NetworkPolicy."""
        return Response(generate_latest(registry), headers={"Content-Type": CONTENT_TYPE_LATEST})

    return app


app = create_app()
