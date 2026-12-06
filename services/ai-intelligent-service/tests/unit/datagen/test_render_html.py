"""Render HTML: tất định, luôn có nhãn dữ liệu giả lập, và escape văn bản tự do."""

from dataclasses import replace

from evals.datagen.render_html import HtmlRenderer
from evals.datagen.spec import InvoiceSpec


def test_same_spec_renders_identical_html(golden_by_case: dict[str, InvoiceSpec]) -> None:
    spec = golden_by_case["H1"]
    assert HtmlRenderer().render(spec) == HtmlRenderer().render(spec)


def test_e_invoice_shows_watermark_metadata_and_total(golden_by_case: dict[str, InvoiceSpec]) -> None:
    html = HtmlRenderer().render(golden_by_case["H1"])
    assert "DỮ LIỆU GIẢ LẬP" in html
    assert '<meta name="data-class" content="SYNTHETIC">' in html
    assert "HÓA ĐƠN GIÁ TRỊ GIA TĂNG" in html
    assert "21.838.000" in html
    assert "Hai mươi mốt triệu tám trăm ba mươi tám nghìn đồng" in html


def test_handwritten_slip_uses_its_own_template(golden_by_case: dict[str, InvoiceSpec]) -> None:
    html = HtmlRenderer().render(golden_by_case["M3"])
    assert "PHIẾU SỬA CHỮA" in html
    assert "DỮ LIỆU GIẢ LẬP" in html
    assert "51K-284.56" in html


def test_free_text_is_escaped(golden_by_case: dict[str, InvoiceSpec]) -> None:
    spec = golden_by_case["E3"]
    hostile = replace(spec, invoice=replace(spec.invoice, free_text_notes="<script>alert(1)</script>"))
    html = HtmlRenderer().render(hostile)
    assert "<script>" not in html
    assert "&lt;script&gt;" in html


def test_font_dir_is_configurable(golden_by_case: dict[str, InvoiceSpec]) -> None:
    html = HtmlRenderer(font_dir_url="assets/f").render(golden_by_case["H1"])
    assert "assets/f/BeVietnamPro-Regular.ttf" in html
