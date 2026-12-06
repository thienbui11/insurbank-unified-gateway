"""Dữ liệu tra cứu hóa đơn điện tử giả lập (thiết kế OCR, mục 5.7). Port tra cứu viết ở tuần 6.

Registry ghi các hóa đơn "đã cấp mã" theo bộ khóa của cổng thuế. Hóa đơn bị sửa vẫn ghi giá trị gốc
(cổng thuế giữ bản thật), nên tra cứu sẽ lộ ra chỗ lệch. Không ghi phiếu viết tay (không phải hóa đơn
điện tử) và hóa đơn mang MST không có trong danh mục.
"""

from collections.abc import Iterable

from evals.datagen.spec import InvoiceSpec, TamperKind
from insurbank_ai.domain.invoice.extraction import InvoiceType

_REGISTERED_FIELDS = ("issue_date", "total_amount", "lookup_code")


def registry_entry(spec: InvoiceSpec) -> dict[str, object] | None:
    invoice = spec.invoice
    if invoice.invoice_type is InvoiceType.REPAIR_SLIP_HANDWRITTEN:
        return None
    if TamperKind.UNKNOWN_TAX_CODE in spec.labels.kinds:
        return None
    originals: dict[str, str] = {}
    for tampering in spec.labels.tampering:
        originals.update(tampering.original)
    current = {
        "issue_date": invoice.issue_date.isoformat() if invoice.issue_date else None,
        "total_amount": int(invoice.total_amount) if invoice.total_amount is not None else None,
        "lookup_code": invoice.lookup_code,
    }
    entry: dict[str, object] = {
        "seller_tax_code": invoice.seller_tax_code,
        "invoice_symbol": invoice.invoice_symbol,
        "invoice_no": invoice.invoice_no,
    }
    for name in _REGISTERED_FIELDS:
        if name in originals:
            entry[name] = int(originals[name]) if name == "total_amount" else originals[name]
        else:
            entry[name] = current[name]
    return entry


def build_registry(specs: Iterable[InvoiceSpec]) -> list[dict[str, object]]:
    """Một mục cho mỗi bộ khóa (MST, ký hiệu, số); hóa đơn nộp lại (H3) chỉ xuất hiện một lần."""
    seen: set[tuple[object, ...]] = set()
    entries = []
    for spec in specs:
        entry = registry_entry(spec)
        if entry is None:
            continue
        key = (entry["seller_tax_code"], entry["invoice_symbol"], entry["invoice_no"])
        if key not in seen:
            seen.add(key)
            entries.append(entry)
    return entries
