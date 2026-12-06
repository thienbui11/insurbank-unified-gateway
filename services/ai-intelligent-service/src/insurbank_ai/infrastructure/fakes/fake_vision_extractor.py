"""Extractor giả cho test và bộ chấm điểm OCR (thiết kế OCR, mục 5.6). Không gọi model nào.

Tra đáp án theo `sha256` của byte đầu vào (PNG, hoặc HTML ở chế độ `--no-render`). Bảng đáp án do
người dùng fake tự dựng, nên `src/` không đọc manifest hay phụ thuộc công cụ `evals/`. Ảnh không có
trong bảng thì ném `UnknownImageError`, không bao giờ trả kết quả bịa.

Mỗi hồ sơ lỗi là một hàm thuần `(đáp án, rng) -> kết quả đọc`, RNG lấy theo `f"{seed}:{sha256}"` nên
cùng ảnh, cùng seed thì cùng lỗi.
"""

import hashlib
import json
import random
import unicodedata
from collections.abc import Callable, Mapping
from dataclasses import asdict, replace
from decimal import Decimal
from enum import StrEnum
from typing import Any, Final

from insurbank_ai.application.ports.vision import ExtractionResult
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType
from insurbank_ai.domain.invoice.validation import required_fields
from insurbank_ai.domain.invoice.vi_money_words import to_words


class FakeProfile(StrEnum):
    PERFECT = "PERFECT"
    """Trả đúng chữ in."""
    DROP_DIACRITICS = "DROP_DIACRITICS"
    """Bỏ dấu tiếng Việt ở các trường chữ (tên, địa chỉ, mô tả, tiền bằng chữ)."""
    DIGIT_SWAP = "DIGIT_SWAP"
    """Nhầm chữ số đầu của một trường tiền."""
    WORDS_COPY_DIGITS = "WORDS_COPY_DIGITS"
    """Ghi tiền bằng chữ theo tổng bằng số thay vì đọc dòng chữ (lỗi kiểu CARLAR)."""
    MISSING_FIELDS = "MISSING_FIELDS"
    """Bỏ trống một trường bắt buộc."""


class UnknownImageError(LookupError):
    """Ảnh không có trong bảng đáp án."""


Distortion = Callable[[InvoiceExtraction, random.Random], InvoiceExtraction]

_TEXT_FIELDS: Final = (
    "seller_name",
    "seller_address",
    "buyer_name",
    "diagnosis_or_damage",
    "amount_in_words",
    "free_text_notes",
)
"""Trường chữ có dấu. Mã (ký hiệu, số, MST, biển số) không có dấu nên không đụng tới."""


def strip_diacritics(text: str) -> str:
    """ "Bệnh viện Đa khoa" → "Benh vien Da khoa". "đ/Đ" không tách dấu được qua NFD nên đổi riêng."""
    decomposed = unicodedata.normalize("NFD", text.replace("đ", "d").replace("Đ", "D"))
    return unicodedata.normalize("NFC", "".join(c for c in decomposed if not unicodedata.combining(c)))


def _perfect(truth: InvoiceExtraction, rng: random.Random) -> InvoiceExtraction:
    return truth


def _drop_diacritics(truth: InvoiceExtraction, rng: random.Random) -> InvoiceExtraction:
    def strip(value: str | None) -> str | None:
        return None if value is None else strip_diacritics(value)

    lines = tuple(
        replace(item, description=strip(item.description), unit=strip(item.unit)) for item in truth.line_items
    )
    # Tên trường động (lấy từ danh sách cố định) nên mypy không kiểm được kiểu theo từng trường.
    changes: dict[str, Any] = {name: strip(getattr(truth, name)) for name in _TEXT_FIELDS}
    return replace(truth, line_items=lines, **changes)


def _digit_swap(truth: InvoiceExtraction, rng: random.Random) -> InvoiceExtraction:
    targets: list[tuple[str, int | None]] = [
        (name, None) for name in ("total_amount", "subtotal", "vat_amount") if getattr(truth, name)
    ]
    targets += [("line_items", i) for i, item in enumerate(truth.line_items) if item.amount]
    if not targets:
        return truth
    name, index = rng.choice(targets)
    current: Decimal = getattr(truth, name) if index is None else truth.line_items[index].amount or Decimal(0)
    digits = str(int(current))
    misread = Decimal(rng.choice([d for d in "123456789" if d != digits[0]]) + digits[1:])
    if index is None:
        change: dict[str, Any] = {name: misread}
        return replace(truth, **change)
    lines = list(truth.line_items)
    lines[index] = replace(lines[index], amount=misread)
    return replace(truth, line_items=tuple(lines))


def _words_copy_digits(truth: InvoiceExtraction, rng: random.Random) -> InvoiceExtraction:
    if truth.total_amount is None:
        return truth
    return replace(truth, amount_in_words=to_words(int(truth.total_amount)))


def _missing_field(truth: InvoiceExtraction, rng: random.Random) -> InvoiceExtraction:
    name = rng.choice(required_fields(truth.invoice_type))
    blank: dict[str, Any] = {name: () if name == "line_items" else None}
    return replace(truth, **blank)


DISTORTIONS: Final[Mapping[FakeProfile, Distortion]] = {
    FakeProfile.PERFECT: _perfect,
    FakeProfile.DROP_DIACRITICS: _drop_diacritics,
    FakeProfile.DIGIT_SWAP: _digit_swap,
    FakeProfile.WORDS_COPY_DIGITS: _words_copy_digits,
    FakeProfile.MISSING_FIELDS: _missing_field,
}


class FakeVisionExtractor:
    """Hiện thực `VisionExtractorPort` bằng bảng đáp án; `invoice_type` chỉ để khớp chữ ký port."""

    def __init__(
        self,
        answers: Mapping[str, InvoiceExtraction],
        profile: FakeProfile = FakeProfile.PERFECT,
        seed: int = 0,
    ) -> None:
        self._answers = dict(answers)
        self._profile = profile
        self._seed = seed

    @property
    def extractor_id(self) -> str:
        return f"fake:{self._profile.value}"

    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        digest = hashlib.sha256(image).hexdigest()
        truth = self._answers.get(digest)
        if truth is None:
            raise UnknownImageError(f"Không có đáp án cho ảnh sha256={digest[:12]}…")
        extraction = DISTORTIONS[self._profile](truth, random.Random(f"{self._seed}:{digest}"))
        raw = json.dumps(asdict(extraction), ensure_ascii=False, sort_keys=True, default=str)
        return ExtractionResult(extraction=extraction, extractor_id=self.extractor_id, raw_output=raw)
