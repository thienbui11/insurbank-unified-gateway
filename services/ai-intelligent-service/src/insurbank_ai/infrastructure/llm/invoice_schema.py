"""Model Pydantic ở biên cho đầu ra JSON của Vision model (thiết kế OCR, mục 5.2 và 5.4).

Mọi trường đều tùy chọn vì ảnh có thể không in trường đó. Tiền nhận số nguyên hoặc chuỗi: chuỗi có dấu
phân cách hàng nghìn được chuẩn hóa bằng `parse_vnd` (không đổi chữ số). Số có phần lẻ, ngày không
hợp lệ, JSON cụt, sai kiểu đều ném `ExtractionUnparseable` kèm nguyên văn đầu ra, không đoán. Loại
chứng từ lấy từ tham số của người gọi, không lấy từ model.
"""

import re
from datetime import date
from decimal import Decimal, InvalidOperation
from typing import Annotated, Any, Final

from pydantic import (
    BaseModel,
    BeforeValidator,
    ConfigDict,
    StrictFloat,
    StrictInt,
    StrictStr,
    ValidationError,
)

from insurbank_ai.application.ports.vision import ExtractionUnparseable
from insurbank_ai.domain.invoice.amounts import AmountFormatError, parse_vnd
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType, LineItem, VatRate

_ISO_DATE: Final = re.compile(r"\d{4}-\d{2}-\d{2}")
_VN_DATE: Final = re.compile(r"(\d{2})/(\d{2})/(\d{4})")
_MONEY_FIELDS: Final = ("subtotal", "vat_amount", "total_amount")
_DATE_FIELDS: Final = ("issue_date", "service_start", "service_end")
FREE_TEXT_NOTES_MAX_CHARS: Final = 500
"""Trần độ dài `free_text_notes` gửi trong schema. Ghi chú dài nhất trong đáp án là 92 ký tự (golden E3)."""


def _vat_rate_as_text(value: object) -> object:
    """Model hay trả thuế suất là số (10) thay vì chuỗi ("10")."""
    return str(value) if isinstance(value, int) and not isinstance(value, bool) else value


Money = StrictInt | StrictFloat | StrictStr
Quantity = StrictInt | StrictFloat | StrictStr
VatRateField = Annotated[VatRate | None, BeforeValidator(_vat_rate_as_text)]


class _LineItemModel(BaseModel):
    model_config = ConfigDict(extra="ignore")

    description: StrictStr | None = None
    item_code: StrictStr | None = None
    unit: StrictStr | None = None
    quantity: Quantity | None = None
    unit_price: Money | None = None
    amount: Money | None = None
    vat_rate: VatRateField = None


class InvoiceModel(BaseModel):
    model_config = ConfigDict(extra="ignore")

    invoice_symbol: StrictStr | None = None
    invoice_no: StrictStr | None = None
    issue_date: StrictStr | None = None
    lookup_code: StrictStr | None = None
    tax_authority_code: StrictStr | None = None
    seller_name: StrictStr | None = None
    seller_tax_code: StrictStr | None = None
    seller_address: StrictStr | None = None
    buyer_name: StrictStr | None = None
    buyer_citizen_id: StrictStr | None = None
    service_start: StrictStr | None = None
    service_end: StrictStr | None = None
    diagnosis_or_damage: StrictStr | None = None
    plate_number: StrictStr | None = None
    line_items: list[_LineItemModel] | None = None
    subtotal: Money | None = None
    vat_amount: Money | None = None
    total_amount: Money | None = None
    amount_in_words: StrictStr | None = None
    currency: StrictStr | None = None
    free_text_notes: StrictStr | None = None


def response_json_schema() -> dict[str, Any]:
    """JSON Schema gửi cho Gemini (`responseJsonSchema`) và Ollama (`format`).

    Khác model parse ở hai điểm, đều để chặn lỗi đo được ở R3 lần 1 (prompt v1, 271/300 tài liệu lỗi):

    - **Mọi khóa đều `required`** (giá trị vẫn được `null`). Grammar của Ollama cho bỏ khóa tùy chọn,
      và model đã bỏ `line_items` ở 269/293 đầu ra rồi dồn chữ vào `free_text_notes`. Khóa bắt buộc
      buộc model đi qua từng trường theo thứ tự schema; Gemini cũng giữ thứ tự này.
    - **`free_text_notes` có `maxLength`.** Model lặp tiêu đề hóa đơn tới hết `num_predict` thì JSON bị
      cắt. Grammar Ollama đóng chuỗi ở trần nên JSON vẫn hợp lệ. Gemini bỏ qua `maxLength`.

    Trường ngày **không** có `format: date`: thử trên Ollama 0.40.21, model muốn chép `02/10/2026` thì
    grammar ép ra `0210-02-06`, ngày ISO hợp lệ nhưng sai. Dạng in `DD/MM/YYYY` do `parse_extraction` đổi.

    Model parse (`InvoiceModel`) vẫn để mọi trường tùy chọn và không giới hạn độ dài: đầu ra thiếu khóa
    hay ghi chú dài hơn trần vẫn đọc được, không đổi thành lỗi.
    """
    schema = InvoiceModel.model_json_schema()
    for obj in (schema, schema["$defs"]["_LineItemModel"]):
        obj["required"] = list(obj["properties"])
    _string_branch(schema, "free_text_notes")["maxLength"] = FREE_TEXT_NOTES_MAX_CHARS
    return schema


def _string_branch(schema: dict[str, Any], name: str) -> dict[str, Any]:
    """Nhánh `{"type": "string"}` trong `anyOf` của một trường `StrictStr | None`."""
    branch: dict[str, Any] = next(b for b in schema["properties"][name]["anyOf"] if b.get("type") == "string")
    return branch


def parse_extraction(raw: str, invoice_type: InvoiceType) -> InvoiceExtraction:
    """Đọc đầu ra thô của model thành `InvoiceExtraction`.

    Raises:
        ExtractionUnparseable: JSON hỏng, sai kiểu, tiền hoặc ngày không chuẩn hóa được.
    """
    try:
        model = InvoiceModel.model_validate_json(raw)
        return _to_domain(model, invoice_type)
    except ValidationError as exc:
        raise ExtractionUnparseable(_first_error(exc), raw) from exc
    except (AmountFormatError, ValueError, InvalidOperation) as exc:
        raise ExtractionUnparseable(str(exc), raw) from exc


def _first_error(exc: ValidationError) -> str:
    error = exc.errors()[0]
    location = ".".join(str(part) for part in error["loc"]) or "(gốc)"
    return f"{location}: {error['msg']}"


def _to_domain(model: InvoiceModel, invoice_type: InvoiceType) -> InvoiceExtraction:
    data: dict[str, Any] = {}
    for name in InvoiceModel.model_fields:
        value = getattr(model, name)
        if name == "line_items":
            data[name] = tuple(_to_line(line) for line in value or [])
        elif name in _MONEY_FIELDS:
            data[name] = _money(value)
        elif name in _DATE_FIELDS:
            data[name] = _iso_date(name, value)
        else:
            data[name] = value
    return InvoiceExtraction(invoice_type=invoice_type, **data)


def _to_line(line: _LineItemModel) -> LineItem:
    return LineItem(
        description=line.description,
        item_code=line.item_code,
        unit=line.unit,
        quantity=_quantity(line.quantity),
        unit_price=_money(line.unit_price),
        amount=_money(line.amount),
        vat_rate=line.vat_rate,
    )


def _money(value: int | float | str | None) -> Decimal | None:
    if value is None:
        return None
    if isinstance(value, str):
        return parse_vnd(value)
    number = Decimal(value) if isinstance(value, int) else Decimal(str(value))
    if not number.is_finite() or number != number.to_integral_value():
        raise ValueError(f"Số tiền phải là số nguyên đồng: {value!r}")
    return number.to_integral_value()


def _quantity(value: int | float | str | None) -> Decimal | None:
    if value is None:
        return None
    number = Decimal(value) if isinstance(value, int) else Decimal(str(value).strip())
    if not number.is_finite():
        raise ValueError(f"Số lượng không hợp lệ: {value!r}")
    return number


def _iso_date(name: str, value: str | None) -> date | None:
    """Nhận `YYYY-MM-DD` hoặc dạng in trên chứng từ Việt Nam `DD/MM/YYYY`, đổi sang `date`.

    Dạng in chỉ đổi chỗ các nhóm chữ số, không đổi chữ số nào (như `parse_vnd` với tiền): thứ tự
    ngày/tháng là quy ước của chứng từ Việt Nam, không phải đoán. Dạng khác hoặc ngày không có thật
    thì từ chối.
    """
    if value is None:
        return None
    printed = _VN_DATE.fullmatch(value)
    if printed is not None:
        day, month, year = printed.groups()
        value = f"{year}-{month}-{day}"
    if not _ISO_DATE.fullmatch(value):
        raise ValueError(f"{name}: ngày phải có dạng YYYY-MM-DD hoặc DD/MM/YYYY, nhận {value!r}")
    try:
        return date.fromisoformat(value)
    except ValueError as exc:
        raise ValueError(f"{name}: ngày không có thật: {value!r}") from exc
