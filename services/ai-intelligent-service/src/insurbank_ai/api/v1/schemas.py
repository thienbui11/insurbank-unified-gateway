"""Schema HTTP của API OCR (Pydantic chỉ nằm ở biên).

Hợp đồng chính thức: `contracts/openapi/ai-service.yaml`.

Trường cấp job dùng camelCase như các API khác của repo (`jobId`, `createdAt`). `result` giữ nguyên
hình dạng worker đã ghi (snake_case, trùng schema `InvoiceExtraction` của hợp đồng). Tiền trong
`result.extraction` là chuỗi thập phân không cố định số lẻ (VD `"16300000"`, `"1000.5"`), đúng như
worker đã ghi; schema ở đây không đổi kiểu, nên không có bước nào biến tiền thành số thực.

Ngoại lệ duy nhất là dữ liệu định danh người mua (`_public_extraction`): số CCCD không ra khỏi service này,
vì Policy chuyển nguyên kết quả tới trình duyệt và không màn hình nào cần nó.
"""

from collections.abc import Mapping
from datetime import datetime
from typing import Final
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, JsonValue
from pydantic.alias_generators import to_camel

from insurbank_ai.application.ports.ocr_jobs import JobStatus, JobView
from insurbank_ai.infrastructure.pii.masking import mask_pii

_BUYER_FREE_TEXT: Final = ("buyer_name", "diagnosis_or_damage", "free_text_notes")
"""Ô chữ mà model có thể chép kèm số CCCD của người mua. Không gồm mã số thuế, ký hiệu, số hóa đơn và số tiền:
Policy băm ba mã đầu để chống chi trùng (ADR-0017), che nhầm là mất chốt chặn đó."""


class _CamelModel(BaseModel):
    model_config = ConfigDict(alias_generator=to_camel, populate_by_name=True)


class OcrJobAccepted(_CamelModel):
    job_id: UUID
    status: JobStatus


class ExtractorInfo(_CamelModel):
    provider: str | None
    model: str | None
    model_digest: str | None
    prompt_version: str | None
    fallback_reason: str | None


class FindingOut(BaseModel):
    code: str
    field: str
    expected: str | None
    actual: str | None


class VerificationOut(BaseModel):
    status: str
    mismatched_fields: list[str]


class OcrResult(BaseModel):
    extraction: dict[str, JsonValue]
    findings: list[FindingOut]
    verification: VerificationOut
    field_confidence: dict[str, float | None] = Field(
        description=(
            "Tỷ lệ đúng đã đo cho (model, digest, prompt, tình huống kiểm tra); null khi không có bảng khớp."
        )
    )
    confidence_table: str | None
    review_required: bool
    review_reasons: list[str]


class OcrJobOut(_CamelModel):
    job_id: UUID
    status: JobStatus
    created_at: datetime
    completed_at: datetime | None
    failure_reason: str | None
    purged_at: datetime | None
    result: OcrResult | None
    extractor: ExtractorInfo | None

    @classmethod
    def from_view(cls, view: JobView) -> "OcrJobOut":
        return cls(
            job_id=view.id,
            status=view.status,
            created_at=view.created_at,
            completed_at=view.completed_at,
            failure_reason=view.failure_reason,
            purged_at=view.purged_at,
            # Job đã dọn (purged_at có giá trị) có result NULL trong DB: trả null, giữ status cũ.
            result=None if view.result is None else _public_result(view.result),
            extractor=None if view.extractor is None else _extractor(view.extractor),
        )


def _public_result(stored: Mapping[str, object]) -> OcrResult:
    result = OcrResult.model_validate(dict(stored))
    return result.model_copy(update={"extraction": _public_extraction(result.extraction)})


def _public_extraction(stored: Mapping[str, JsonValue]) -> dict[str, JsonValue]:
    """Bản trả ra ngoài: bỏ số CCCD, che dãy số giống CCCD trong ô chữ. Bản đầy đủ chỉ nằm ở DB."""
    public = {name: value for name, value in stored.items() if name != "buyer_citizen_id"}
    for name in _BUYER_FREE_TEXT:
        text = public.get(name)
        if isinstance(text, str):
            public[name] = mask_pii(text)
    lines = public.get("line_items")
    if isinstance(lines, list):
        public["line_items"] = [_masked_line(line) for line in lines]
    return public


def _masked_line(line: JsonValue) -> JsonValue:
    if isinstance(line, dict) and isinstance(description := line.get("description"), str):
        return {**line, "description": mask_pii(description)}
    return line


def _extractor(data: Mapping[str, str | None]) -> ExtractorInfo:
    return ExtractorInfo(
        provider=data.get("extractor_id"),
        model=data.get("model"),
        model_digest=data.get("model_digest"),
        prompt_version=data.get("prompt_version"),
        fallback_reason=data.get("fallback_reason"),
    )
