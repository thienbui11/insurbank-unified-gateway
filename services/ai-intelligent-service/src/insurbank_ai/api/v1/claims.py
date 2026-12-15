"""API thẩm định bồi thường **đồng bộ** (thiết kế tuần 8, mục 12).

- `POST /v1/claims/assess` chạy thẩm định ngay rồi trả 201. Bước LLM có trần
  `CLAIM_AUDIT_TIMEOUT_SECONDS`; quá trần thì hồ sơ là `MANUAL_REVIEW`, nên request luôn kết thúc. Bên gọi
  đặt timeout lớn hơn trần đó.
- `Idempotency-Key` bắt buộc (8–128 ký tự in được, không khoảng trắng). Retry cùng khóa, cùng nội dung
  nhận lại đúng bản đã lưu với `Idempotent-Replayed: true`; cùng khóa khác nội dung là 422.
- Xác thực chạy trước khi kiểm body (dependency con được giải trước trường body): người chưa xác thực
  luôn nhận 401.
- Bản ghi của chủ khác hoặc không tồn tại đều trả 404 (chống IDOR). Job OCR của chủ khác trả 422 như job
  không tồn tại.
"""

import logging
import re
from typing import Annotated, Final
from uuid import UUID

from fastapi import APIRouter, Depends, Header, Request, Response

from insurbank_ai.api.v1.auth import current_owner
from insurbank_ai.api.v1.claim_schemas import AssessClaimRequest, ClaimAssessmentOut
from insurbank_ai.api.v1.problems import ProblemError
from insurbank_ai.application.claim.submit_assessment import (
    IdempotencyKeyReusedError,
    InvoiceTypeMismatchError,
    OcrJobFailedError,
    OcrJobNotFoundError,
    OcrJobNotReadyError,
    OcrResultPurgedError,
    SubmitAssessment,
    SubmitClaimAssessment,
)
from insurbank_ai.application.ports.claim_assessments import ClaimAssessmentRepository
from insurbank_ai.application.ports.ocr_jobs import Owner
from insurbank_ai.domain.policy.benefits import UnknownProductVersionError

logger = logging.getLogger(__name__)

OCR_RETRY_AFTER_SECONDS: Final = 5
REPLAYED_HEADER: Final = "Idempotent-Replayed"
_IDEMPOTENCY_KEY: Final = re.compile(r"[\x21-\x7e]{8,128}")
"""ASCII in được, không khoảng trắng: khóa được lưu và so sánh nguyên văn."""

router = APIRouter(prefix="/v1/claims", tags=["claims"])


def get_submit_assessment(request: Request) -> SubmitClaimAssessment:
    submit: SubmitClaimAssessment = request.app.state.submit_claim_assessment
    return submit


def get_assessment_repository(request: Request) -> ClaimAssessmentRepository:
    repo: ClaimAssessmentRepository = request.app.state.claim_assessment_repository
    return repo


def _not_found() -> ProblemError:
    return ProblemError(
        404, "CLAIM_ASSESSMENT_NOT_FOUND", "Không tìm thấy thẩm định", "Không có thẩm định với id này"
    )


def _idempotency_key(raw: str | None) -> str:
    if raw is None or _IDEMPOTENCY_KEY.fullmatch(raw) is None:
        raise ProblemError(
            400,
            "INVALID_IDEMPOTENCY_KEY",
            "Idempotency-Key không hợp lệ",
            "Header Idempotency-Key bắt buộc, 8-128 ký tự ASCII in được, không khoảng trắng",
        )
    return raw


def _problem(error: Exception) -> ProblemError:
    match error:
        case IdempotencyKeyReusedError():
            return ProblemError(
                422,
                "IDEMPOTENCY_KEY_REUSED",
                "Idempotency-Key đã dùng",
                "Idempotency-Key này đã dùng cho một request có nội dung khác",
            )
        case UnknownProductVersionError():
            return ProblemError(
                422,
                "CLAIM_UNKNOWN_PRODUCT_VERSION",
                "Phiên bản quy tắc không hỗ trợ",
                "productVersion không có bảng quyền lợi để thẩm định tự động",
            )
        case InvoiceTypeMismatchError():
            return ProblemError(
                422,
                "CLAIM_INVOICE_TYPE_MISMATCH",
                "Loại hóa đơn không hợp sản phẩm",
                "Loại hóa đơn của job OCR không thuộc nghiệp vụ của productVersion",
            )
        case OcrJobNotFoundError():
            return ProblemError(
                422, "CLAIM_OCR_JOB_NOT_FOUND", "Không tìm thấy job OCR", "Không có job OCR với ocrJobId này"
            )
        case OcrJobNotReadyError():
            return ProblemError(
                409,
                "CLAIM_OCR_JOB_NOT_READY",
                "Job OCR chưa xong",
                "Job OCR đang chờ hoặc đang đọc ảnh, thử lại sau",
                headers={"Retry-After": str(OCR_RETRY_AFTER_SECONDS)},
            )
        case OcrJobFailedError():
            return ProblemError(
                422, "CLAIM_OCR_JOB_FAILED", "Job OCR thất bại", "Job OCR không đọc được hóa đơn, nộp lại ảnh"
            )
        case OcrResultPurgedError():
            return ProblemError(
                422,
                "CLAIM_OCR_RESULT_PURGED",
                "Kết quả OCR đã bị dọn",
                "Kết quả OCR đã quá hạn lưu, nộp lại ảnh",
            )
    raise error


_EXPECTED: Final = (
    IdempotencyKeyReusedError,
    UnknownProductVersionError,
    InvoiceTypeMismatchError,
    OcrJobNotFoundError,
    OcrJobNotReadyError,
    OcrJobFailedError,
    OcrResultPurgedError,
)


@router.post(
    "/assess",
    status_code=201,
    response_model=ClaimAssessmentOut,
    summary="Thẩm định một yêu cầu bồi thường từ kết quả OCR (đồng bộ)",
)
async def assess_claim(
    body: AssessClaimRequest,
    response: Response,
    owner: Annotated[Owner, Depends(current_owner)],
    submit: Annotated[SubmitClaimAssessment, Depends(get_submit_assessment)],
    idempotency_key: Annotated[str | None, Header(alias="Idempotency-Key")] = None,
) -> ClaimAssessmentOut:
    request = SubmitAssessment(
        owner=owner,
        idempotency_key=_idempotency_key(idempotency_key),
        request_hash=body.request_hash(),
        claim_id=body.claim_id,
        product_version=body.product_version,
        ocr_job_id=body.ocr_job_id,
        facts=body.facts(),
    )
    try:
        outcome = await submit(request)
    except _EXPECTED as error:
        raise _problem(error) from None

    stored = outcome.stored
    logger.info(
        "Thẩm định %s cho job OCR %s (decision=%s, replayed=%s)",
        stored.id,
        stored.ocr_job_id,
        stored.result.get("decision"),
        outcome.replayed,
    )
    response.headers["Location"] = f"/v1/claims/assessments/{stored.id}"
    response.headers[REPLAYED_HEADER] = "true" if outcome.replayed else "false"
    return ClaimAssessmentOut.from_stored(stored)


@router.get(
    "/assessments/{assessment_id}",
    response_model=ClaimAssessmentOut,
    summary="Một kết quả thẩm định đã lưu",
)
async def get_assessment(
    assessment_id: str,
    owner: Annotated[Owner, Depends(current_owner)],
    repo: Annotated[ClaimAssessmentRepository, Depends(get_assessment_repository)],
) -> ClaimAssessmentOut:
    try:
        parsed = UUID(assessment_id)
    except ValueError:
        raise _not_found() from None
    stored = await repo.get(parsed, owner)
    if stored is None:
        raise _not_found()
    return ClaimAssessmentOut.from_stored(stored)
