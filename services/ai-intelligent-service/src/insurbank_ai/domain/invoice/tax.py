"""Quy tắc tính thuế GTGT dùng chung cho bộ sinh dữ liệu và bộ kiểm tra cứng.

Đây là nơi duy nhất định nghĩa cách làm tròn. Nếu bộ sinh và bộ kiểm tra làm tròn khác nhau, mọi hóa
đơn sạch có thuế sẽ bị báo `VAT_MISMATCH` giả.
"""

from decimal import ROUND_HALF_UP, Decimal

from insurbank_ai.domain.invoice.extraction import VatRate

_DONG = Decimal(1)


def vat_amount(subtotal: Decimal, rate: VatRate) -> Decimal:
    """Thuế của một nhóm thuế suất = tiền hàng × thuế suất, làm tròn half-up tới đồng.

    Hóa đơn thật có thể làm tròn theo từng dòng; dung sai cho trường hợp đó nằm ngoài phạm vi
    (thiết kế OCR, mục 5.1).
    """
    return (subtotal * rate.fraction).quantize(_DONG, rounding=ROUND_HALF_UP)
