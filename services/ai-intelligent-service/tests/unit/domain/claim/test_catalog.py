"""Danh mục giá tham chiếu: danh sách đóng mã cho LLM và giá cho `PRICE_INFLATION`."""

from decimal import Decimal
from pathlib import Path

import pytest

from insurbank_ai.domain.claim.catalog import parse_price_catalog
from insurbank_ai.domain.fraud import LineOfBusiness

CSV = Path(__file__).resolve().parents[6] / "mock-data" / "price_reference.csv"


def test_parses_the_mock_price_reference_split_by_line_of_business() -> None:
    catalog = parse_price_catalog(CSV.read_text(encoding="utf-8"))

    health = catalog.prices_for(LineOfBusiness.HEALTH)
    motor = catalog.prices_for(LineOfBusiness.MOTOR)
    assert health["MED-ROOM-STD"] == Decimal(1_200_000)
    assert motor["AUTO-HEAD-VIOS"] == Decimal(6_800_000)
    assert not set(health) & set(motor)
    assert len(health) + len(motor) == 20
    assert all(item.description for item in catalog.items_for(LineOfBusiness.MOTOR))


@pytest.mark.parametrize(
    ("text", "problem"),
    [
        ("item_code,description,reference_price_vnd,line_of_business\nX,a,abc,HEALTH\n", "dòng 2"),
        ("item_code,description,reference_price_vnd,line_of_business\nX,a,10,BOAT\n", "dòng 2"),
        ("item_code,description,reference_price_vnd,line_of_business\nX,a,10,HEALTH\nX,b,20,HEALTH\n", "X"),
        ("code,price\nX,10\n", "tiêu đề"),
    ],
)
def test_rejects_malformed_catalogues(text: str, problem: str) -> None:
    with pytest.raises(ValueError, match=problem):
        parse_price_catalog(text)
