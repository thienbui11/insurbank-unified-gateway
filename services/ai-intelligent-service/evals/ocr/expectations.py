"""Mã kỳ vọng của từng tài liệu, suy từ cấu tạo đặc tả chứ KHÔNG chạy bộ kiểm tra hay bước tra cứu.

`labels.expected_findings` chỉ có mã của bộ kiểm tra cứng (bảng `EXPECTED_FINDINGS`, giữ nguyên để
bộ dữ liệu `gen1-seed20261115` đã build vẫn dùng được). Mã của bước tra cứu HĐĐT suy thêm ở đây từ
cách bộ sinh dựng sổ đăng ký (`registry_entry`), nếu không bộ chấm sẽ tự chấm chính nó.
"""

from typing import Final

from evals.datagen.registry import registry_entry
from evals.datagen.spec import WEEK5_DETECTABLE, InvoiceSpec, TamperKind
from insurbank_ai.domain.invoice.extraction import InvoiceType
from insurbank_ai.domain.invoice.validation import FindingCode
from insurbank_ai.domain.invoice.verification import COMPARED_FIELDS

DETECTABLE: Final = WEEK5_DETECTABLE | {TamperKind.UNKNOWN_TAX_CODE}
"""Loại giả mạo đã có bộ phát hiện: 6 loại của bộ kiểm tra cứng và MST lạ (bước tra cứu).
`DUPLICATE_INVOICE_NO` vẫn chưa có (Fraud Score DUP_INVOICE, Module 2)."""


def expected_codes(spec: InvoiceSpec) -> frozenset[FindingCode]:
    codes = set(spec.labels.expected_findings)
    if spec.invoice.invoice_type is not InvoiceType.REPAIR_SLIP_HANDWRITTEN and registry_entry(spec) is None:
        codes.add(FindingCode.EINVOICE_NOT_FOUND)
    # Sổ đăng ký giữ giá trị GỐC của ngày và tổng tiền, nên sửa một trong hai thì tra cứu báo lệch.
    if any(name in t.original for t in spec.labels.tampering for name in COMPARED_FIELDS):
        codes.add(FindingCode.EINVOICE_MISMATCH)
    return frozenset(codes)
