"""Danh mục giá tham chiếu (`mock-data/price_reference.csv`).

Hai vai: danh sách đóng mã danh mục mà LLM được chọn khi phân loại dòng, và giá tham chiếu cho tín hiệu
`PRICE_INFLATION`. Đọc từ văn bản CSV (bên gọi đọc file), nên vẫn là code thuần.

Mỗi mã có **đơn vị tính** của giá tham chiếu (`giờ`, `chai`, `tấm`...): đơn giá chỉ so được với giá
tham chiếu cùng đơn vị. Đo ở tuần 8b: LLM gán mã "Nhân công/giờ" cho dòng nhân công trọn gói, code so gói
với giờ và báo nhầm giá vượt 6,5 lần.
"""

import csv
import io
from dataclasses import dataclass
from decimal import Decimal, InvalidOperation

from insurbank_ai.domain.fraud import LineOfBusiness

_HEADER = ["item_code", "description", "reference_price_vnd", "line_of_business", "unit"]


@dataclass(frozen=True)
class CatalogItem:
    code: str
    description: str
    reference_price: Decimal
    line_of_business: LineOfBusiness
    unit: str
    """Đơn vị tính của giá tham chiếu, đúng chữ in trên chứng từ (VD `lần`, `chai`, `giờ`)."""


@dataclass(frozen=True)
class PriceCatalog:
    items: tuple[CatalogItem, ...]

    def items_for(self, line_of_business: LineOfBusiness) -> tuple[CatalogItem, ...]:
        return tuple(i for i in self.items if i.line_of_business is line_of_business)

    def prices_for(self, line_of_business: LineOfBusiness) -> dict[str, Decimal]:
        return {i.code: i.reference_price for i in self.items_for(line_of_business)}

    def units_for(self, line_of_business: LineOfBusiness) -> dict[str, str]:
        return {i.code: i.unit for i in self.items_for(line_of_business)}


def parse_price_catalog(text: str) -> PriceCatalog:
    rows = list(csv.reader(io.StringIO(text.lstrip("﻿"))))
    if not rows or rows[0] != _HEADER:
        raise ValueError(f"Sai tiêu đề danh mục giá, cần {','.join(_HEADER)}")
    items: list[CatalogItem] = []
    seen: set[str] = set()
    for number, row in enumerate(rows[1:], start=2):
        if not row:
            continue
        try:
            code, description, price, lob, unit = row
            if not unit.strip():
                raise ValueError("Thiếu đơn vị tính")
            item = CatalogItem(
                code.strip(), description.strip(), Decimal(price), LineOfBusiness(lob.strip()), unit.strip()
            )
        except (ValueError, InvalidOperation) as exc:
            raise ValueError(f"Danh mục giá sai ở dòng {number}: {row}") from exc
        if item.code in seen:
            raise ValueError(f"Mã danh mục trùng: {item.code}")
        seen.add(item.code)
        items.append(item)
    return PriceCatalog(tuple(items))
