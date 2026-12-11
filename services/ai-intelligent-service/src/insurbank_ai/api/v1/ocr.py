"""API OCR bất đồng bộ (thiết kế OCR, mục 5.8): POST ảnh → 202 + job, GET job → kết quả.

- Xác thực chạy **trước** khi đọc body: multipart được parse tay trong handler (không khai `File`/`Form`
  ở chữ ký, vì FastAPI parse body trước cả dependency), nên người chưa xác thực không đẩy được file lên.
  `Content-Length` vượt giới hạn thì trả 413 ngay, không đọc body. Thiếu `Content-Length` (upload
  chunked) thì trả 411: không có độ dài khai trước thì chỉ biết ảnh quá lớn sau khi đã nhận và
  spool hết body, nên client phải gửi body có độ dài.
- Multipart hỏng do Starlette báo 400, được chuẩn hóa thành problem `bad-request` (`problems.py`).
- `Location` là đường dẫn tương đối theo service; gọi qua Gateway thì client tự thêm tiền tố `/ai`.
- Job của chủ khác hoặc không tồn tại đều trả 404 (không lộ việc job tồn tại, chống IDOR).
"""

import logging
from typing import Annotated, Final
from uuid import UUID

from fastapi import APIRouter, Depends, Request, Response
from starlette.datastructures import UploadFile

from insurbank_ai.api.v1.auth import current_owner
from insurbank_ai.api.v1.problems import ProblemError
from insurbank_ai.api.v1.schemas import OcrJobAccepted, OcrJobOut
from insurbank_ai.application.ocr.submit_job import ImageTooLarge, SubmitOcrJob, UnsupportedImageType
from insurbank_ai.application.ports.ocr_jobs import OcrJobRepository, Owner
from insurbank_ai.domain.invoice.extraction import InvoiceType

logger = logging.getLogger(__name__)

RETRY_AFTER_SECONDS: Final = 5
_MULTIPART_OVERHEAD: Final = 64 * 1024
"""Phần body ngoài ảnh (boundary, header từng phần, `invoiceType`) được phép khi kiểm `Content-Length`."""

router = APIRouter(prefix="/v1/ocr", tags=["ocr"])

_MULTIPART_BODY: Final = {
    "required": True,
    "content": {
        "multipart/form-data": {
            "schema": {
                "type": "object",
                "required": ["image", "invoiceType"],
                "properties": {
                    "image": {"type": "string", "format": "binary", "description": "PNG hoặc JPEG"},
                    "invoiceType": {"type": "string", "enum": [t.value for t in InvoiceType]},
                },
            }
        }
    },
}
"""Body khai tay cho tài liệu tự sinh, vì handler parse multipart tay (xem docstring module)."""


def get_submit_job(request: Request) -> SubmitOcrJob:
    submit: SubmitOcrJob = request.app.state.submit_ocr_job
    return submit


def get_job_repository(request: Request) -> OcrJobRepository:
    repo: OcrJobRepository = request.app.state.ocr_job_repository
    return repo


def _too_large(max_bytes: int) -> ProblemError:
    return ProblemError(413, "OCR_IMAGE_TOO_LARGE", "Ảnh quá lớn", f"Ảnh tối đa {max_bytes} byte")


def _job_not_found() -> ProblemError:
    return ProblemError(404, "OCR_JOB_NOT_FOUND", "Không tìm thấy job", "Không có job OCR với id này")


def _length_required() -> ProblemError:
    return ProblemError(
        411,
        "OCR_LENGTH_REQUIRED",
        "Thiếu Content-Length",
        "Gửi ảnh với header Content-Length (không nhận upload chunked)",
    )


def _declared_length(request: Request) -> int | None:
    raw = request.headers.get("content-length")
    return int(raw) if raw is not None and raw.isdigit() else None


@router.post(
    "/invoices",
    status_code=202,
    response_model=OcrJobAccepted,
    summary="Nộp ảnh hóa đơn để đọc bất đồng bộ",
    openapi_extra={"requestBody": _MULTIPART_BODY},
)
async def submit_invoice(
    request: Request,
    response: Response,
    owner: Annotated[Owner, Depends(current_owner)],
    submit: Annotated[SubmitOcrJob, Depends(get_submit_job)],
) -> OcrJobAccepted:
    declared = _declared_length(request)
    if declared is None:
        raise _length_required()
    if declared > submit.max_bytes + _MULTIPART_OVERHEAD:
        raise _too_large(submit.max_bytes)

    async with request.form(max_files=1, max_fields=4) as form:
        raw_type = form.get("invoiceType")
        try:
            invoice_type = InvoiceType(raw_type) if isinstance(raw_type, str) else None
        except ValueError:
            invoice_type = None
        if invoice_type is None:
            allowed = ", ".join(t.value for t in InvoiceType)
            raise ProblemError(
                422,
                "OCR_INVALID_INVOICE_TYPE",
                "Loại hóa đơn không hợp lệ",
                f"invoiceType phải là: {allowed}",
            )
        upload = form.get("image")
        if not isinstance(upload, UploadFile):
            raise ProblemError(422, "INVALID_REQUEST", "Dữ liệu không hợp lệ", "Thiếu phần image (file)")
        # Đọc tối đa giới hạn + 1 byte: đủ để biết ảnh vượt giới hạn mà không nạp cả file vào bộ nhớ.
        image = await upload.read(submit.max_bytes + 1)
        content_type = upload.content_type or ""

    try:
        job = await submit(owner, invoice_type, image, content_type)
    except ImageTooLarge:
        raise _too_large(submit.max_bytes) from None
    except UnsupportedImageType:
        raise ProblemError(
            415, "OCR_UNSUPPORTED_MEDIA_TYPE", "Định dạng ảnh không hỗ trợ", "Chỉ nhận ảnh PNG hoặc JPEG"
        ) from None

    logger.info("Nhận job OCR %s (status=%s)", job.id, job.status.value)
    response.headers["Location"] = f"/v1/ocr/jobs/{job.id}"
    response.headers["Retry-After"] = str(RETRY_AFTER_SECONDS)
    return OcrJobAccepted(job_id=job.id, status=job.status)


@router.get("/jobs/{job_id}", response_model=OcrJobOut, summary="Trạng thái và kết quả một job OCR")
async def get_job(
    job_id: str,
    owner: Annotated[Owner, Depends(current_owner)],
    repo: Annotated[OcrJobRepository, Depends(get_job_repository)],
) -> OcrJobOut:
    try:
        parsed = UUID(job_id)
    except ValueError:
        # Id sai định dạng thì chắc chắn không có job: cùng câu trả lời 404 như job của chủ khác.
        raise _job_not_found() from None
    view = await repo.get(parsed, owner)
    if view is None:
        raise _job_not_found()
    return OcrJobOut.from_view(view)
