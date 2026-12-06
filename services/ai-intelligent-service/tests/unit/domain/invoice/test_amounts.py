import random
from decimal import Decimal

import pytest

from insurbank_ai.domain.invoice.amounts import AmountFormatError, format_vnd, parse_vnd


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("21.838.000", 21_838_000),
        ("21,838,000", 21_838_000),
        ("21 838 000", 21_838_000),
        ("21 838 000", 21_838_000),
        ("21838000", 21_838_000),
        ("1.234", 1_234),
        ("0", 0),
        ("950", 950),
        ("21.838.000đ", 21_838_000),
        ("21.838.000 đồng", 21_838_000),
        ("21.838.000 VND", 21_838_000),
        ("  12.250.000  ", 12_250_000),
    ],
)
def test_should_parse_vietnamese_amount_formats(text: str, expected: int) -> None:
    assert parse_vnd(text) == Decimal(expected)


@pytest.mark.parametrize(
    "text",
    ["", "đồng", "1.234,5", "12.34", "1,234.567", "1.234 567", "12.3456", "-1.000", "1.0e6", "abc", "1..000"],
)
def test_should_reject_ambiguous_or_invalid_amounts(text: str) -> None:
    with pytest.raises(AmountFormatError):
        parse_vnd(text)


def test_should_format_with_dot_thousand_separators() -> None:
    assert format_vnd(21_838_000) == "21.838.000"
    assert format_vnd(0) == "0"
    assert format_vnd(Decimal("950")) == "950"


@pytest.mark.parametrize("value", [-1, Decimal("1.5")])
def test_should_refuse_to_format_negative_or_fractional_amounts(value: int | Decimal) -> None:
    with pytest.raises(ValueError, match="nguyên không âm"):
        format_vnd(value)


def test_should_round_trip_format_and_parse() -> None:
    rng = random.Random(20261115)
    for _ in range(1_000):
        value = rng.randrange(0, 10**12)
        assert parse_vnd(format_vnd(value)) == value
