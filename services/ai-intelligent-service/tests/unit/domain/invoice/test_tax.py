from decimal import Decimal

import pytest

from insurbank_ai.domain.invoice.extraction import VatRate
from insurbank_ai.domain.invoice.tax import vat_amount


@pytest.mark.parametrize(
    ("subtotal", "rate", "expected"),
    [
        (14_818_182, VatRate.TEN, 1_481_818),  # M1: 14.818.182 + 1.481.818 = 16.300.000
        (12_400_000, VatRate.TEN, 1_240_000),
        (1_000_005, VatRate.TEN, 100_001),  # 100.000,5 → làm tròn lên
        (1_000_004, VatRate.TEN, 100_000),  # 100.000,4 → làm tròn xuống
        (100_010, VatRate.FIVE, 5_001),  # 5.000,5 → làm tròn lên
        (1_000_000, VatRate.EIGHT, 80_000),
        (21_838_000, VatRate.KCT, 0),
        (21_838_000, VatRate.ZERO, 0),
    ],
)
def test_should_round_vat_half_up_to_whole_dong(subtotal: int, rate: VatRate, expected: int) -> None:
    assert vat_amount(Decimal(subtotal), rate) == Decimal(expected)


def test_only_positive_rates_are_taxable() -> None:
    assert [rate for rate in VatRate if rate.is_taxable] == [VatRate.FIVE, VatRate.EIGHT, VatRate.TEN]
