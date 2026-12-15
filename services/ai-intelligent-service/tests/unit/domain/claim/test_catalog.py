"""Danh mục giá tham chiếu: danh sách đóng mã cho LLM và giá cho `PRICE_INFLATION`."""

from decimal import Decimal
from pathlib import Path

import pytest

from insurbank_ai.domain.claim.catalog import parse_price_catalog
from insurbank_ai.domain.fraud import LineOfBusiness

CSV = Path(__file__).resolve().parents[6] / "mock-data" / "price_reference.csv"
HEADER = "item_code,description,reference_price_vnd,line_of_business,unit"


def test_parses_the_mock_price_reference_split_by_line_of_business() -> None:
    catalog = parse_price_catalog(CSV.read_text(encoding="utf-8"))

    health = catalog.prices_for(LineOfBusiness.HEALTH)
    motor = catalog.prices_for(LineOfBusiness.MOTOR)
    assert health["MED-ROOM-STD"] == Decimal(1_200_000)
    assert motor["AUTO-HEAD-VIOS"] == Decimal(6_800_000)
    assert not set(health) & set(motor)
    assert len(health) + len(motor) == 20
    assert all(item.description for item in catalog.items_for(LineOfBusiness.MOTOR))


def test_every_item_has_the_unit_its_reference_price_is_quoted_in() -> None:
    catalog = parse_price_catalog(CSV.read_text(encoding="utf-8"))

    assert all(item.unit for item in catalog.items)
    assert catalog.units_for(LineOfBusiness.MOTOR)["AUTO-LABOR-HR"] == "giờ"
    assert catalog.units_for(LineOfBusiness.HEALTH)["MED-IV"] == "chai"


@pytest.mark.parametrize(
    ("text", "problem"),
    [
        (f"{HEADER}\nX,a,abc,HEALTH,lần\n", "dòng 2"),
        (f"{HEADER}\nX,a,10,BOAT,lần\n", "dòng 2"),
        (f"{HEADER}\nX,a,10,HEALTH,lần\nX,b,20,HEALTH,lần\n", "X"),
        (f"{HEADER}\nX,a,10,HEALTH,\n", "dòng 2"),
        ("item_code,description,reference_price_vnd,line_of_business\nX,a,10,HEALTH\n", "tiêu đề"),
        ("code,price\nX,10\n", "tiêu đề"),
    ],
)
def test_rejects_malformed_catalogues(text: str, problem: str) -> None:
    with pytest.raises(ValueError, match=problem):
        parse_price_catalog(text)
