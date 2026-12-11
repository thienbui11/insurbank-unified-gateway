"""Sổ đăng ký hóa đơn điện tử giả lập đọc từ file JSON (dữ liệu tổng hợp, ADR-0009).

File do `evals/datagen/registry.py` sinh: hóa đơn bị sửa được đăng ký bằng giá trị GỐC; hóa đơn
sai MST và phiếu viết tay không có trong sổ. Đọc một lần khi khởi tạo; file thiếu hoặc hỏng thì mọi
lần tra cứu trả `UNAVAILABLE` (không bao giờ coi là hợp lệ). Không log nội dung hóa đơn.
"""

import json
import logging
from datetime import date
from decimal import Decimal
from pathlib import Path
from typing import Final

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType
from insurbank_ai.domain.invoice.verification import (
    KEY_FIELDS,
    FieldMismatch,
    VerificationResult,
    VerificationStatus,
)

_logger = logging.getLogger(__name__)

_Key = tuple[str, str, str]
_Entry = tuple[date, Decimal]

_UNAVAILABLE: Final = VerificationResult(
    VerificationStatus.UNAVAILABLE, detail="Sổ đăng ký hóa đơn không đọc được."
)


def _money(value: Decimal) -> str:
    return str(int(value)) if value == value.to_integral_value() else str(value)


class JsonEInvoiceRegistry:
    def __init__(self, path: Path | None) -> None:
        self._entries: dict[_Key, _Entry] | None = self._load(path)

    @staticmethod
    def _load(path: Path | None) -> dict[_Key, _Entry] | None:
        if path is None:
            return None
        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
            entries: dict[_Key, _Entry] = {}
            for e in raw["entries"]:
                key = (
                    str(e["seller_tax_code"]).strip(),
                    str(e["invoice_symbol"]).strip(),
                    str(e["invoice_no"]).strip(),
                )
                entries[key] = (date.fromisoformat(e["issue_date"]), Decimal(str(e["total_amount"])))
        except (OSError, ValueError, KeyError, TypeError, ArithmeticError):
            _logger.warning("Không đọc được sổ đăng ký hóa đơn điện tử")
            return None
        return entries

    async def verify(self, extraction: InvoiceExtraction) -> VerificationResult:
        if extraction.invoice_type is InvoiceType.REPAIR_SLIP_HANDWRITTEN:
            return VerificationResult(
                VerificationStatus.NOT_ELIGIBLE,
                detail="Phiếu viết tay không phải hóa đơn điện tử.",
            )
        if self._entries is None:
            return _UNAVAILABLE

        values = tuple(getattr(extraction, name) for name in KEY_FIELDS)
        missing = tuple(n for n, v in zip(KEY_FIELDS, values, strict=True) if not v or not v.strip())
        if missing:
            return VerificationResult(
                VerificationStatus.NOT_FOUND,
                detail=f"Thiếu trường khóa để tra cứu: {', '.join(missing)}.",
            )
        key: _Key = (values[0].strip(), values[1].strip(), values[2].strip())
        registered = self._entries.get(key)
        if registered is None:
            return VerificationResult(
                VerificationStatus.NOT_FOUND, detail="Không có hóa đơn khớp bộ ba MST, ký hiệu, số."
            )

        reg_date, reg_total = registered
        mismatches: list[FieldMismatch] = []
        if extraction.issue_date != reg_date:
            read = extraction.issue_date.isoformat() if extraction.issue_date else "(trống)"
            mismatches.append(FieldMismatch("issue_date", reg_date.isoformat(), read))
        if extraction.total_amount is None or extraction.total_amount != reg_total:
            read = _money(extraction.total_amount) if extraction.total_amount is not None else "(trống)"
            mismatches.append(FieldMismatch("total_amount", _money(reg_total), read))
        if mismatches:
            return VerificationResult(VerificationStatus.MISMATCH, tuple(mismatches))
        return VerificationResult(VerificationStatus.VERIFIED)
