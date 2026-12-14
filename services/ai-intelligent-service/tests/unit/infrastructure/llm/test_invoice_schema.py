"""Kiểm tra model biên và `parse_extraction` (thiết kế OCR, mục 5.4)."""

import json
from datetime import date
from decimal import Decimal
from typing import Any

import pytest

from insurbank_ai.application.ports.vision import ExtractionUnparseable
from insurbank_ai.domain.invoice.extraction import InvoiceType, VatRate
from insurbank_ai.infrastructure.llm.invoice_schema import (
    FREE_TEXT_NOTES_MAX_CHARS,
    parse_extraction,
    response_json_schema,
)

# Đầu ra thật của Qwen3-VL 8b-instruct cho ảnh golden-H1 trong spike (dữ liệu giả lập), giữ nguyên
# cả lỗi của model: `plate_number` chứa mã cơ quan thuế bị cụt, ký hiệu `1C26TAP` đúng.
SPIKE_H1_RAW = """{
    "invoice_symbol": "1C26TAP",
    "invoice_no": "00012873",
    "issue_date": "2026-10-05",
    "lookup_code": "AP2026-7KQ9X1",
    "seller_name": "Bệnh viện Đa khoa An Phúc",
    "seller_tax_code": "0319876543",
    "seller_address": "18 Đường Lam Sơn, Phường An Phú, TP. Hồ Chí Minh",
    "buyer_name": "Nguyễn Minh Anh",
    "service_start": "2026-10-02",
    "service_end": "2026-10-05",
    "diagnosis_or_damage": "K35.8 Viêm ruột thừa cấp",
    "plate_number": "00AD92210A58F6A9DAD4259722032BEC7",
    "line_items": [
        {
            "description": "Giường bệnh thường",
            "unit": "ngày",
            "quantity": 3,
            "unit_price": 1500000,
            "amount": 4500000,
            "vat_rate": "KCT"
        },
        {
            "description": "Phẫu thuật nội soi cắt ruột thừa",
            "unit": "lần",
            "quantity": 1,
            "unit_price": 13500000,
            "amount": 13500000,
            "vat_rate": "KCT"
        },
        {
            "description": "Chụp CT ổ bụng có cản quang",
            "unit": "lần",
            "quantity": 1,
            "unit_price": 2400000,
            "amount": 2400000,
            "vat_rate": "KCT"
        },
        {
            "description": "Ceftriaxone 1g",
            "unit": "lọ",
            "quantity": 6,
            "unit_price": 48000,
            "amount": 288000,
            "vat_rate": "KCT"
        },
        {
            "description": "Xét nghiệm máu, sinh hóa",
            "unit": "lần",
            "quantity": 1,
            "unit_price": 1150000,
            "amount": 1150000,
            "vat_rate": "KCT"
        }
    ],
    "subtotal": 21838000,
    "vat_amount": 0,
    "total_amount": 21838000,
    "amount_in_words": "Hai mươi một triệu tám trăm ba mươi tám nghìn đồng",
    "free_text_notes": null
}"""


def test_parses_spike_output_for_golden_h1() -> None:
    result = parse_extraction(SPIKE_H1_RAW, InvoiceType.HOSPITAL)

    assert result.total_amount == Decimal("21838000")
    assert result.subtotal == Decimal("21838000")
    assert result.vat_amount == Decimal("0")
    assert result.issue_date == date(2026, 10, 5)
    assert result.service_start == date(2026, 10, 2)
    assert result.invoice_symbol == "1C26TAP"
    assert result.invoice_no == "00012873"
    assert len(result.line_items) == 5
    assert result.line_items[3].quantity == Decimal("6")
    assert result.line_items[3].amount == Decimal("288000")
    assert result.line_items[0].vat_rate is VatRate.KCT
    assert result.free_text_notes is None


def test_money_with_thousand_separators_is_normalized() -> None:
    raw = json.dumps({"total_amount": "16.300.000", "subtotal": "16,300,000"})

    result = parse_extraction(raw, InvoiceType.GARAGE)

    assert result.total_amount == Decimal("16300000")
    assert result.subtotal == Decimal("16300000")


def test_float_with_fraction_is_unparseable() -> None:
    with pytest.raises(ExtractionUnparseable):
        parse_extraction('{"total_amount": 16300000.5}', InvoiceType.GARAGE)


def test_integral_float_is_accepted() -> None:
    result = parse_extraction('{"total_amount": 16300000.0}', InvoiceType.GARAGE)

    assert result.total_amount == Decimal("16300000")


def test_string_money_with_fraction_is_unparseable() -> None:
    with pytest.raises(ExtractionUnparseable):
        parse_extraction('{"total_amount": "16.300.000,5"}', InvoiceType.GARAGE)


def test_truncated_json_is_unparseable_and_keeps_raw() -> None:
    raw = SPIKE_H1_RAW[:200]

    with pytest.raises(ExtractionUnparseable) as caught:
        parse_extraction(raw, InvoiceType.HOSPITAL)

    assert caught.value.raw_output == raw


def test_invalid_date_is_unparseable() -> None:
    with pytest.raises(ExtractionUnparseable):
        parse_extraction('{"issue_date": "2026-13-01"}', InvoiceType.HOSPITAL)


@pytest.mark.parametrize("field", ["issue_date", "service_start", "service_end"])
def test_vietnamese_printed_date_is_normalized_to_iso_without_changing_digits(field: str) -> None:
    # Golden v2: 4/12 tài liệu lỗi chỉ vì model chép nguyên `02/10/2026` vào `service_start`.
    result = parse_extraction(json.dumps({field: "02/10/2026"}), InvoiceType.HOSPITAL)

    assert getattr(result, field) == date(2026, 10, 2)


@pytest.mark.parametrize(
    "value",
    [
        "2/10/2026",
        "02/10/26",
        "02-10-2026",
        "02.10.2026",
        "31/02/2026",
        "02/13/2026",
        "10/2026",
        " 02/10/2026",
    ],
)
def test_other_date_shapes_and_impossible_dates_are_still_unparseable(value: str) -> None:
    with pytest.raises(ExtractionUnparseable, match="service_start"):
        parse_extraction(json.dumps({"service_start": value}), InvoiceType.HOSPITAL)


def test_wrong_type_is_unparseable() -> None:
    with pytest.raises(ExtractionUnparseable):
        parse_extraction('{"invoice_no": 12873}', InvoiceType.HOSPITAL)


def test_missing_fields_become_none() -> None:
    result = parse_extraction("{}", InvoiceType.GARAGE)

    assert result.total_amount is None
    assert result.issue_date is None
    assert result.invoice_no is None
    assert result.line_items == ()


def test_integer_vat_rate_and_fractional_quantity_are_accepted() -> None:
    raw = json.dumps({"line_items": [{"vat_rate": 10, "quantity": 1.5, "unit_price": "40.000"}]})

    line = parse_extraction(raw, InvoiceType.GARAGE).line_items[0]

    assert line.vat_rate is VatRate.TEN
    assert line.quantity == Decimal("1.5")
    assert line.unit_price == Decimal("40000")


def test_invoice_type_comes_from_argument_not_model() -> None:
    result = parse_extraction('{"invoice_type": "HOSPITAL"}', InvoiceType.GARAGE)

    assert result.invoice_type is InvoiceType.GARAGE


def test_schema_has_no_field_confidence_and_lists_schema2_fields() -> None:
    from dataclasses import fields

    from insurbank_ai.domain.invoice.extraction import InvoiceExtraction

    properties = response_json_schema()["properties"]
    assert isinstance(properties, dict)

    expected = {f.name for f in fields(InvoiceExtraction)} - {"invoice_type"}
    assert set(properties) == expected
    assert "field_confidence" not in properties


def _objects(schema: dict[str, Any]) -> list[dict[str, Any]]:
    """Hóa đơn và dòng hàng: hai object mà grammar của model phải đi qua."""
    return [schema, schema["$defs"]["_LineItemModel"]]


def test_schema_requires_every_key_so_constrained_decoding_cannot_skip_fields() -> None:
    # R3 lần 1 (prompt v1): khóa tùy chọn bị bỏ, line_items chỉ có ở 24/293 đầu ra.
    for obj in _objects(response_json_schema()):
        assert obj["required"] == list(obj["properties"])


def test_required_keys_still_accept_null_when_the_image_does_not_print_the_field() -> None:
    for obj in _objects(response_json_schema()):
        for name, prop in obj["properties"].items():
            assert {"type": "null"} in prop["anyOf"], name


def test_free_text_notes_is_capped_so_a_repetition_loop_still_ends_as_valid_json() -> None:
    branches = response_json_schema()["properties"]["free_text_notes"]["anyOf"]

    assert {"type": "string", "maxLength": FREE_TEXT_NOTES_MAX_CHARS} in branches
    assert FREE_TEXT_NOTES_MAX_CHARS == 500


@pytest.mark.parametrize("field", ["issue_date", "service_start", "service_end"])
def test_date_fields_have_no_format_constraint_in_the_schema(field: str) -> None:
    # Thử trên Ollama 0.40.21: model muốn chép `02/10/2026` thì grammar `format: date` ép ra `0210-02-06`,
    # một ngày ISO hợp lệ nhưng sai. Thà để parser chuẩn hóa dạng in còn hơn biến lỗi ồn thành lỗi im lặng.
    branches = response_json_schema()["properties"][field]["anyOf"]

    assert branches == [{"type": "string"}, {"type": "null"}]


def test_parse_keeps_notes_longer_than_the_cap_because_gemini_ignores_max_length() -> None:
    notes = "x" * (FREE_TEXT_NOTES_MAX_CHARS + 1)

    result = parse_extraction(json.dumps({"free_text_notes": notes}), InvoiceType.HOSPITAL)

    assert result.free_text_notes == notes


def test_parse_still_accepts_output_that_omits_keys() -> None:
    result = parse_extraction('{"total_amount": 1000}', InvoiceType.HOSPITAL)

    assert result.total_amount == Decimal("1000")
    assert result.line_items == ()
