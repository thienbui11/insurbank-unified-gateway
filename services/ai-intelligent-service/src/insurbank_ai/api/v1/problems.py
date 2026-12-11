"""Lỗi HTTP theo RFC 9457 cho toàn service, cùng hình dạng với `Problems` của Payment Service.

Body: `type` = `https://insurbank.dev/problems/<ma-loi>`, `title`, `status`, `detail`, `code` (mã
`UPPER_SNAKE` ổn định cho client lập trình theo) và `correlationId` nếu có. `detail` không bao giờ chứa
stack trace, SQL, tên class hay giá trị client gửi lên (có thể là dữ liệu nhạy cảm).
"""

from collections.abc import Mapping
from http import HTTPStatus
from typing import Final

import structlog
from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException as StarletteHTTPException

PROBLEM_TYPE_BASE: Final = "https://insurbank.dev/problems/"
PROBLEM_MEDIA_TYPE: Final = "application/problem+json"


class ProblemError(Exception):
    """Ném từ router để trả một problem; handler chung dựng response."""

    def __init__(
        self,
        status: int,
        code: str,
        title: str,
        detail: str,
        headers: Mapping[str, str] | None = None,
    ) -> None:
        super().__init__(code)
        self.status = status
        self.code = code
        self.title = title
        self.detail = detail
        self.headers = dict(headers or {})


def problem_type(code: str) -> str:
    """`OCR_JOB_NOT_FOUND` → `https://insurbank.dev/problems/ocr-job-not-found`."""
    return PROBLEM_TYPE_BASE + code.lower().replace("_", "-")


def problem_response(
    status: int,
    code: str,
    title: str,
    detail: str,
    headers: Mapping[str, str] | None = None,
) -> JSONResponse:
    body: dict[str, object] = {
        "type": problem_type(code),
        "title": title,
        "status": status,
        "detail": detail,
        "code": code,
    }
    correlation_id = structlog.contextvars.get_contextvars().get("correlation_id")
    if correlation_id is not None:
        body["correlationId"] = correlation_id
    return JSONResponse(body, status_code=status, headers=dict(headers or {}), media_type=PROBLEM_MEDIA_TYPE)


def internal_error_response() -> JSONResponse:
    return problem_response(500, "INTERNAL_ERROR", "Lỗi hệ thống", "Có lỗi xảy ra, vui lòng thử lại")


async def _problem_error(request: Request, exc: ProblemError) -> JSONResponse:
    return problem_response(exc.status, exc.code, exc.title, exc.detail, exc.headers)


async def _validation_error(request: Request, exc: RequestValidationError) -> JSONResponse:
    # Chỉ nêu vị trí trường sai, không lặp lại giá trị client gửi.
    locations = sorted({".".join(str(part) for part in err.get("loc", ())) for err in exc.errors()})
    return problem_response(
        422, "INVALID_REQUEST", "Dữ liệu không hợp lệ", "Trường không hợp lệ: " + ", ".join(locations)
    )


async def _http_error(request: Request, exc: StarletteHTTPException) -> JSONResponse:
    # Lỗi của framework (404 route, 405, 400 multipart hỏng...): giữ mã HTTP, chuẩn hóa type/code.
    try:
        status = HTTPStatus(exc.status_code)
        code, title = status.name, status.phrase
    except ValueError:
        code, title = f"HTTP_{exc.status_code}", "Lỗi HTTP"
    return problem_response(exc.status_code, code, title, title, exc.headers)


def install_problem_handlers(app: FastAPI) -> None:
    # Decorator của FastAPI nhận handler có tham số lỗi hẹp; add_exception_handler thì mypy không cho.
    app.exception_handler(ProblemError)(_problem_error)
    app.exception_handler(RequestValidationError)(_validation_error)
    app.exception_handler(StarletteHTTPException)(_http_error)
