"""Schema HTTP của API OCR (Pydantic chỉ nằm ở biên).

Hợp đồng chính thức: `contracts/openapi/ai-service.yaml`.

Trường cấp job dùng camelCase như các API khác của repo (`jobId`, `createdAt`). `result` giữ nguyên
hình dạng worker đã ghi (snake_case, trùng schema `InvoiceExtraction` của hợp đồng). Tiền trong
`result.extraction` là chuỗi thập phân không cố định số lẻ (VD `"16300000"`, `"1000.5"`), đúng như
worker đã ghi; schema ở đây không đổi kiểu, nên không có bước nào biến tiền thành số thực.

Ngoại lệ duy nhất là dữ liệu định danh người mua (`_public_result`): số CCCD không ra khỏi service này,
vì Policy chuyển nguyên kết quả tới trình duyệt và không màn hình nào cần nó.
"""

from collections.abc import Mapping
from datetime import datetime
from typing import Final
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field, JsonValue
from pydantic.alias_generators import to_camel

from insurbank_ai.application.ports.ocr_jobs import JobStatus, JobView
from insurbank_ai.domain.pii.masking import mask_pii

_AS_PRINTED: Final = frozenset(
    {
        "invoice_type", "invoice_symbol", "invoice_no", "lookup_code", "tax_authority_code",
        "seller_tax_code", "issue_date", "service_start", "service_end",
        "subtotal", "vat_amount", "total_amount", "currency",
        "quantity", "unit_price", "amount", "vat_rate",
    }
)  # fmt: skip
"""Trường trả nguyên văn: định danh hóa đơn và người bán, ngày, tiền. Policy băm mã số thuế, ký hiệu, số hóa
đơn để chống chi trùng (ADR-0017), che nhầm là mất chốt đó. Mọi trường khác bị che, kể cả trường thêm sau."""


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
    """Bản trả ra ngoài: không có số giấy tờ của người mua. Bản đầy đủ chỉ nằm ở DB."""
    result = OcrResult.model_validate(dict(stored))
    citizen_id = result.extraction.get("buyer_citizen_id")
    known = citizen_id if isinstance(citizen_id, str) else None
    public = {
        name: _public_value(name, value, known)
        for name, value in result.extraction.items()
        if name != "buyer_citizen_id"
    }
    return result.model_copy(update={"extraction": public})


def _public_value(name: str, value: JsonValue, known: str | None) -> JsonValue:
    if isinstance(value, str):
        return value if name in _AS_PRINTED else mask_pii(value, known)
    if isinstance(value, list):
        return [_public_value(name, item, known) for item in value]
    if isinstance(value, dict):
        return {key: _public_value(key, item, known) for key, item in value.items()}
    return value


def _extractor(data: Mapping[str, str | None]) -> ExtractorInfo:
    return ExtractorInfo(
        provider=data.get("extractor_id"),
        model=data.get("model"),
        model_digest=data.get("model_digest"),
        prompt_version=data.get("prompt_version"),
        fallback_reason=data.get("fallback_reason"),
    )
