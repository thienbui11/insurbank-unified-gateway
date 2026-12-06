"""Render đặc tả thành HTML bằng Jinja2 (autoescape bật: văn bản tự do như ca E3 không thành HTML).

Cùng đặc tả thì cùng byte HTML: không chèn thời gian, không phụ thuộc thứ tự dict.
"""

from collections.abc import Callable
from datetime import date
from decimal import Decimal
from pathlib import Path
from typing import Final

from jinja2 import Environment, FileSystemLoader, StrictUndefined

from evals.datagen.spec import InvoiceSpec
from insurbank_ai.domain.invoice.amounts import format_vnd
from insurbank_ai.domain.invoice.extraction import InvoiceType, VatRate

TEMPLATES_DIR: Final = Path(__file__).parent / "templates"
FONTS_DIR: Final = Path(__file__).parent / "assets" / "fonts"


def _money(value: Decimal | None) -> str:
    return "" if value is None else format_vnd(value)


def _qty(value: Decimal | None) -> str:
    if value is None:
        return ""
    return str(int(value)) if value == value.to_integral_value() else f"{value:f}".replace(".", ",")


def _rate(value: VatRate | None) -> str:
    if value is None:
        return ""
    return "KCT" if value is VatRate.KCT else f"{value.value}%"


def _dmy(value: date | None) -> str:
    return "" if value is None else value.strftime("%d/%m/%Y")


def _part(fmt: str) -> Callable[[date | None], str]:
    def render(value: date | None) -> str:
        return "" if value is None else value.strftime(fmt)

    return render


class HtmlRenderer:
    def __init__(self, font_dir_url: str = "../fonts") -> None:
        """`font_dir_url`: đường dẫn tương đối từ file HTML tới thư mục font của bộ dữ liệu."""
        self._font_dir_url = font_dir_url
        self._env = Environment(
            loader=FileSystemLoader(TEMPLATES_DIR),
            autoescape=True,
            undefined=StrictUndefined,
            keep_trailing_newline=True,
        )
        self._env.filters.update(
            money=_money, qty=_qty, rate=_rate, dmy=_dmy, day=_part("%d"), month=_part("%m"), year=_part("%Y")
        )

    def render(self, spec: InvoiceSpec) -> str:
        invoice = spec.invoice
        template_name = (
            "handwritten_slip.html.j2"
            if invoice.invoice_type is InvoiceType.REPAIR_SLIP_HANDWRITTEN
            else "e_invoice.html.j2"
        )
        return self._env.get_template(template_name).render(
            inv=invoice,
            is_hospital=invoice.invoice_type is InvoiceType.HOSPITAL,
            doc_id=spec.doc_id,
            data_class=spec.data_class,
            font_dir=self._font_dir_url,
        )
