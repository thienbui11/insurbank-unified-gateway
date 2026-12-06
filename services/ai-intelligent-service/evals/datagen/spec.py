"""Đặc tả hóa đơn schema 2: đáp án đúng của bộ dữ liệu OCR (thiết kế OCR, mục 5.1 và 5.4).

Đáp án là **chữ in trên ảnh**, kể cả khi hóa đơn bị sửa. Nhãn giả mạo ghi kẻ giả mạo đã sửa gì;
`expected_findings` lấy từ bảng `EXPECTED_FINDINGS` theo định nghĩa từng loại, không lấy bằng cách
chạy bộ kiểm tra (nếu không bộ kiểm tra sẽ tự chấm chính mình).

JSON ghi `sort_keys`, thụt lề 2, `ensure_ascii=False`, kết thúc bằng xuống dòng: cùng đặc tả thì cùng
byte, điều kiện để bộ sinh tái lập được.
"""

import json
from collections.abc import Iterable, Mapping
from dataclasses import dataclass, field, fields
from datetime import date
from decimal import Decimal
from enum import StrEnum
from pathlib import Path
from typing import Any, Final

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType, LineItem, VatRate
from insurbank_ai.domain.invoice.tax import vat_amount
from insurbank_ai.domain.invoice.validation import FindingCode
from insurbank_ai.domain.invoice.vi_money_words import AmountWordsParseError, parse_words

SCHEMA_VERSION: Final = "2"
DATA_CLASS: Final = "SYNTHETIC"
GENERATOR_VERSION: Final = "1"
"""Tăng khi đổi cách sinh làm thay đổi đặc tả, HTML hoặc ảnh với cùng seed."""


class QualityProfile(StrEnum):
    CLEAN = "CLEAN"
    PHONE = "PHONE"
    POOR = "POOR"


class TamperKind(StrEnum):
    LINE_ARITHMETIC = "LINE_ARITHMETIC"
    LINE_SUM = "LINE_SUM"
    VAT = "VAT"
    TOTAL_OVERWRITE = "TOTAL_OVERWRITE"
    AMOUNT_WORDS_DIGITS = "AMOUNT_WORDS_DIGITS"
    DATE_OUT_OF_SERVICE = "DATE_OUT_OF_SERVICE"
    UNKNOWN_TAX_CODE = "UNKNOWN_TAX_CODE"
    DUPLICATE_INVOICE_NO = "DUPLICATE_INVOICE_NO"


EXPECTED_FINDINGS: Final[Mapping[TamperKind, tuple[FindingCode, ...]]] = {
    TamperKind.LINE_ARITHMETIC: (FindingCode.LINE_ARITHMETIC_MISMATCH,),
    TamperKind.LINE_SUM: (FindingCode.LINE_SUM_MISMATCH,),
    TamperKind.VAT: (FindingCode.VAT_MISMATCH,),
    TamperKind.TOTAL_OVERWRITE: (FindingCode.TOTAL_MISMATCH, FindingCode.AMOUNT_WORDS_DIGITS_MISMATCH),
    TamperKind.AMOUNT_WORDS_DIGITS: (FindingCode.AMOUNT_WORDS_DIGITS_MISMATCH,),
    TamperKind.DATE_OUT_OF_SERVICE: (FindingCode.DATE_INCONSISTENT,),
    # Chưa có bộ phát hiện ở tuần 5: tra cứu HĐĐT (tuần 6) và Fraud Score DUP_INVOICE (Module 2).
    TamperKind.UNKNOWN_TAX_CODE: (),
    TamperKind.DUPLICATE_INVOICE_NO: (),
}
WEEK5_DETECTABLE: Final = frozenset(kind for kind, codes in EXPECTED_FINDINGS.items() if codes)


@dataclass(frozen=True)
class Tampering:
    kind: TamperKind
    original: dict[str, str] = field(default_factory=dict)
    """Giá trị trước khi sửa, theo đường dẫn trường (VD `total_amount`, `line_items[1].amount`).

    Với `DUPLICATE_INVOICE_NO`: `{"previous_claim_id": ...}`.
    """


@dataclass(frozen=True)
class SpecLabels:
    tampering: tuple[Tampering, ...] = ()
    expected_findings: tuple[FindingCode, ...] = ()
    quality_profile: QualityProfile = QualityProfile.CLEAN
    case_id: str | None = None
    degrade_overrides: dict[str, float] = field(default_factory=dict)
    """Ghi đè tham số biến dạng, VD ca E1 `{"rotate_deg": 7}`."""

    @property
    def kinds(self) -> tuple[TamperKind, ...]:
        return tuple(t.kind for t in self.tampering)


@dataclass(frozen=True)
class InvoiceSpec:
    doc_id: str
    invoice: InvoiceExtraction
    labels: SpecLabels
    schema_version: str = SCHEMA_VERSION
    data_class: str = DATA_CLASS


def expected_findings_for(kinds: Iterable[TamperKind]) -> tuple[FindingCode, ...]:
    """Mã bộ kiểm tra phải báo, theo thứ tự khai báo của `FindingCode`."""
    wanted = {code for kind in kinds for code in EXPECTED_FINDINGS[kind]}
    return tuple(code for code in FindingCode if code in wanted)


def labels_for(
    tampering: Iterable[Tampering],
    quality_profile: QualityProfile,
    *,
    case_id: str | None = None,
    degrade_overrides: Mapping[str, float] | None = None,
) -> SpecLabels:
    tampering = tuple(tampering)
    return SpecLabels(
        tampering=tampering,
        expected_findings=expected_findings_for(t.kind for t in tampering),
        quality_profile=quality_profile,
        case_id=case_id,
        degrade_overrides=dict(degrade_overrides or {}),
    )


# ----- JSON -----

_MONEY = frozenset({"subtotal", "vat_amount", "total_amount"})
_DATES = frozenset({"issue_date", "service_start", "service_end"})
_LINE_DECIMALS = frozenset({"quantity", "unit_price", "amount"})


def _json_value(value: object) -> object:
    if isinstance(value, Decimal):
        return int(value) if value == value.to_integral_value() else str(value)
    if isinstance(value, StrEnum):
        return value.value
    if isinstance(value, date):
        return value.isoformat()
    return value


def invoice_to_dict(invoice: InvoiceExtraction) -> dict[str, object]:
    result: dict[str, object] = {}
    for f in fields(invoice):
        value = getattr(invoice, f.name)
        if f.name == "line_items":
            result[f.name] = [
                {lf.name: _json_value(getattr(line, lf.name)) for lf in fields(LineItem)} for line in value
            ]
        else:
            result[f.name] = _json_value(value)
    return result


def invoice_from_dict(data: Mapping[str, Any]) -> InvoiceExtraction:
    known = {f.name for f in fields(InvoiceExtraction)}
    unknown = set(data) - known
    if unknown:
        raise ValueError(f"Trường lạ trong hóa đơn: {sorted(unknown)}")
    values: dict[str, Any] = {}
    for name, raw in data.items():
        if raw is None:
            values[name] = None
        elif name == "invoice_type":
            values[name] = InvoiceType(raw)
        elif name in _MONEY:
            values[name] = Decimal(str(raw))
        elif name in _DATES:
            values[name] = date.fromisoformat(raw)
        elif name == "line_items":
            values[name] = tuple(_line_from_dict(line) for line in raw)
        else:
            values[name] = raw
    return InvoiceExtraction(**values)


def _line_from_dict(data: Mapping[str, Any]) -> LineItem:
    known = {f.name for f in fields(LineItem)}
    unknown = set(data) - known
    if unknown:
        raise ValueError(f"Trường lạ trong dòng hàng: {sorted(unknown)}")
    values: dict[str, Any] = {}
    for name, raw in data.items():
        if raw is None:
            values[name] = None
        elif name in _LINE_DECIMALS:
            values[name] = Decimal(str(raw))
        elif name == "vat_rate":
            values[name] = VatRate(raw)
        else:
            values[name] = raw
    return LineItem(**values)


def spec_to_dict(spec: InvoiceSpec) -> dict[str, object]:
    labels = spec.labels
    return {
        "schema_version": spec.schema_version,
        "doc_id": spec.doc_id,
        "data_class": spec.data_class,
        "invoice": invoice_to_dict(spec.invoice),
        "labels": {
            "tampering": [{"kind": t.kind.value, "original": dict(t.original)} for t in labels.tampering],
            "expected_findings": [code.value for code in labels.expected_findings],
            "quality_profile": labels.quality_profile.value,
            "case_id": labels.case_id,
            "degrade_overrides": dict(labels.degrade_overrides),
        },
    }


def spec_from_dict(data: Mapping[str, Any]) -> InvoiceSpec:
    labels = data["labels"]
    return InvoiceSpec(
        schema_version=data["schema_version"],
        doc_id=data["doc_id"],
        data_class=data["data_class"],
        invoice=invoice_from_dict(data["invoice"]),
        labels=SpecLabels(
            tampering=tuple(
                Tampering(TamperKind(t["kind"]), {str(k): str(v) for k, v in t["original"].items()})
                for t in labels["tampering"]
            ),
            expected_findings=tuple(FindingCode(code) for code in labels["expected_findings"]),
            quality_profile=QualityProfile(labels["quality_profile"]),
            case_id=labels["case_id"],
            degrade_overrides={str(k): float(v) for k, v in labels["degrade_overrides"].items()},
        ),
    )


def dump_spec(spec: InvoiceSpec) -> str:
    return json.dumps(spec_to_dict(spec), ensure_ascii=False, indent=2, sort_keys=True) + "\n"


def load_spec(path: Path) -> InvoiceSpec:
    return spec_from_dict(json.loads(path.read_text(encoding="utf-8")))


# ----- Kiểm tra bất biến của chính đặc tả (độc lập với bộ kiểm tra) -----


def check_spec(spec: InvoiceSpec) -> list[str]:
    """Trả danh sách lỗi của đặc tả; rỗng là hợp lệ.

    Với hóa đơn không mang loại giả mạo nào tuần 5 bắt được, các con số phải khớp nhau. Phần này tự
    tính lại, không gọi `validate()`.
    """
    errors: list[str] = []
    labels = spec.labels
    if spec.schema_version != SCHEMA_VERSION:
        errors.append(f"schema_version phải là {SCHEMA_VERSION}")
    if spec.data_class != DATA_CLASS:
        errors.append(f"data_class phải là {DATA_CLASS}")
    if len(set(labels.kinds)) != len(labels.kinds):
        errors.append("Một loại giả mạo xuất hiện hai lần")
    if labels.expected_findings != expected_findings_for(labels.kinds):
        errors.append("expected_findings không khớp bảng EXPECTED_FINDINGS")
    if not WEEK5_DETECTABLE.intersection(labels.kinds):
        errors.extend(_consistency_errors(spec.invoice))
    return errors


def _consistency_errors(invoice: InvoiceExtraction) -> list[str]:
    errors: list[str] = []
    lines = invoice.line_items
    for index, line in enumerate(lines):
        if None not in (line.quantity, line.unit_price, line.amount) and (
            line.quantity * line.unit_price != line.amount  # type: ignore[operator]
        ):
            errors.append(f"Dòng {index}: số lượng × đơn giá khác thành tiền")
    amounts = [line.amount for line in lines]
    line_sum = sum((a for a in amounts if a is not None), Decimal(0))
    if invoice.subtotal is not None and None not in amounts and line_sum != invoice.subtotal:
        errors.append("Tổng các dòng khác tiền hàng")
    rates = {line.vat_rate for line in lines}
    if invoice.subtotal is not None and invoice.vat_amount is not None and len(rates) == 1:
        rate = next(iter(rates))
        if rate is not None and vat_amount(invoice.subtotal, rate) != invoice.vat_amount:
            errors.append("Tiền thuế khác quy tắc làm tròn")
    subtotal, total = invoice.subtotal, invoice.total_amount
    if subtotal is not None and total is not None and subtotal + (invoice.vat_amount or Decimal(0)) != total:
        errors.append("Tiền hàng + thuế khác tổng")
    if invoice.amount_in_words is not None and invoice.total_amount is not None:
        try:
            if parse_words(invoice.amount_in_words) != invoice.total_amount:
                errors.append("Tiền bằng chữ khác tổng")
        except AmountWordsParseError:
            errors.append("Không đọc được tiền bằng chữ")
    start, end, issued = invoice.service_start, invoice.service_end, invoice.issue_date
    if start is not None and end is not None and start > end:
        errors.append("Ngày kết thúc trước ngày bắt đầu")
    if issued is not None and start is not None and issued < start:
        errors.append("Ngày lập trước ngày bắt đầu")
    return errors
