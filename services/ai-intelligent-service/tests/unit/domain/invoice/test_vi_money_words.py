import random

import pytest

from insurbank_ai.domain.invoice.vi_money_words import AmountWordsParseError, parse_words, to_words


@pytest.mark.parametrize(
    ("value", "expected"),
    [
        (0, "Không đồng"),
        (1, "Một đồng"),
        (10, "Mười đồng"),
        (11, "Mười một đồng"),
        (14, "Mười bốn đồng"),
        (15, "Mười lăm đồng"),
        (20, "Hai mươi đồng"),
        (21, "Hai mươi mốt đồng"),
        (24, "Hai mươi tư đồng"),
        (25, "Hai mươi lăm đồng"),
        (105, "Một trăm linh năm đồng"),
        (110, "Một trăm mười đồng"),
        (1_005, "Một nghìn không trăm linh năm đồng"),
        (1_000_000, "Một triệu đồng"),
        (1_000_005, "Một triệu không trăm linh năm đồng"),
        (21_838_000, "Hai mươi mốt triệu tám trăm ba mươi tám nghìn đồng"),
        (12_250_000, "Mười hai triệu hai trăm năm mươi nghìn đồng"),
        (42_250_000, "Bốn mươi hai triệu hai trăm năm mươi nghìn đồng"),
        (1_000_000_000, "Một tỷ đồng"),
        (
            999_999_999_999,
            "Chín trăm chín mươi chín tỷ chín trăm chín mươi chín triệu "
            "chín trăm chín mươi chín nghìn chín trăm chín mươi chín đồng",
        ),
    ],
)
def test_should_write_canonical_vietnamese_words(value: int, expected: str) -> None:
    assert to_words(value) == expected


@pytest.mark.parametrize("value", [-1, 10**12])
def test_should_reject_values_out_of_range(value: int) -> None:
    with pytest.raises(ValueError, match="phạm vi"):
        to_words(value)


def test_should_round_trip_every_amount_up_to_ten_thousand() -> None:
    for value in range(10_001):
        assert parse_words(to_words(value)) == value


def test_should_round_trip_random_amounts_below_one_trillion() -> None:
    rng = random.Random(20261115)
    for _ in range(10_000):
        value = rng.randrange(0, 10**12)
        assert parse_words(to_words(value)) == value


@pytest.mark.parametrize(
    ("text", "expected"),
    [
        ("hai mươi mốt triệu tám trăm ba mươi tám ngàn đồng", 21_838_000),
        ("Hai mươi mốt triệu tám trăm ba mươi tám nghìn đồng chẵn", 21_838_000),
        ("HAI MƯƠI MỐT TRIỆU TÁM TRĂM BA MƯƠI TÁM NGHÌN ĐỒNG", 21_838_000),
        ("hai mươi mốt triệu, tám trăm ba mươi tám nghìn đồng.", 21_838_000),
        ("  một   trăm   lẻ  năm  ", 105),
        ("một nghìn không trăm lẻ năm đồng", 1_005),
        ("hai mươi bốn", 24),
        ("hai mươi một", 21),
        ("hai mươi năm", 25),
        ("mười nhăm", 15),
        ("một tỉ", 1_000_000_000),
        ("bẩy trăm", 700),
        ("mười hai triệu hai trăm năm mươi nghìn đồng chẵn", 12_250_000),
    ],
)
def test_should_read_common_spelling_variants(text: str, expected: int) -> None:
    assert parse_words(text) == expected


def test_should_read_decomposed_unicode_like_composed() -> None:
    import unicodedata

    decomposed = unicodedata.normalize("NFD", "Hai mươi mốt triệu tám trăm ba mươi tám nghìn đồng")
    assert parse_words(decomposed) == 21_838_000


@pytest.mark.parametrize(
    "text",
    [
        "",
        "đồng",
        "hai hai",
        "hai mười",
        "trăm hai",
        "mươi",
        "một mươi",
        "nghìn",
        "một nghìn một triệu",
        "một triệu một triệu",
        "hai mươi lăm sáu",
        "mười hai triệu kèm",
        "một nghìn tỷ",
        "12.250.000",
    ],
)
def test_should_reject_garbled_words(text: str) -> None:
    with pytest.raises(AmountWordsParseError):
        parse_words(text)
