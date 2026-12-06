"""Số tiền ↔ chữ tiếng Việt ("Hai mươi mốt triệu tám trăm ba mươi tám nghìn đồng").

Hóa đơn in tổng tiền hai lần: bằng số và bằng chữ. So hai giá trị này bằng code là một trong
những cách rẻ nhất để bắt hóa đơn bị tô sửa và bắt lỗi Vision LLM chép chữ theo số (ADR-0015).

- `to_words` sinh một dạng chuẩn duy nhất: "nghìn", "linh", "mốt", "tư", "lăm", "tỷ".
- `parse_words` đọc thêm các biến thể hay gặp trên hóa đơn thật: "ngàn", "lẻ", "tỉ", "một"/"mốt",
  "bốn"/"tư", "năm"/"lăm"/"nhăm", có hoặc không "chẵn"/"đồng". Không chắc thì ném lỗi, không đoán.
"""

import re
import unicodedata
from typing import Final

MAX_EXCLUSIVE: Final = 10**12

_DIGITS: Final = ("không", "một", "hai", "ba", "bốn", "năm", "sáu", "bảy", "tám", "chín")
_SCALES: Final = ("", "nghìn", "triệu", "tỷ")

_DIGIT_WORDS: Final[dict[str, int]] = {
    "không": 0,
    "một": 1,
    "mốt": 1,
    "hai": 2,
    "ba": 3,
    "bốn": 4,
    "tư": 4,
    "năm": 5,
    "lăm": 5,
    "nhăm": 5,
    "sáu": 6,
    "bảy": 7,
    "bẩy": 7,
    "tám": 8,
    "chín": 9,
}
_SCALE_WORDS: Final[dict[str, int]] = {
    "nghìn": 10**3,
    "ngàn": 10**3,
    "triệu": 10**6,
    "tỷ": 10**9,
    "tỉ": 10**9,
}
_TRAILING: Final = re.compile(r"(?:\s+(?:đồng|chẵn|chẳn|vnđ|vnd))+$")


class AmountWordsParseError(ValueError):
    """Chuỗi chữ không đọc được thành một số tiền duy nhất."""


def to_words(value: int) -> str:
    """Đổi số tiền sang chữ, viết hoa chữ cái đầu, kết thúc "đồng". 0 → "Không đồng".

    Raises:
        ValueError: ngoài khoảng 0 ≤ value < 10^12.
    """
    if not 0 <= value < MAX_EXCLUSIVE:
        raise ValueError(f"Ngoài phạm vi 0..10^12: {value}")
    if value == 0:
        return "Không đồng"
    groups = []
    rest = value
    while rest:
        groups.append(rest % 1000)
        rest //= 1000
    words: list[str] = []
    for index in range(len(groups) - 1, -1, -1):
        group = groups[index]
        if group == 0:
            continue
        # Nhóm đứng sau một nhóm khác đọc đủ "không trăm", "linh":
        # 1.005 → "một nghìn không trăm linh năm".
        words.extend(_read_group(group, full=bool(words)))
        if _SCALES[index]:
            words.append(_SCALES[index])
    text = " ".join(words)
    return f"{text[0].upper()}{text[1:]} đồng"


def _read_group(group: int, *, full: bool) -> list[str]:
    hundreds, tens, units = group // 100, group // 10 % 10, group % 10
    words: list[str] = []
    if full or hundreds:
        words += [_DIGITS[hundreds], "trăm"]
    if tens == 0:
        if units and words:
            words.append("linh")
    elif tens == 1:
        words.append("mười")
    else:
        words += [_DIGITS[tens], "mươi"]
    if units:
        words.append(_unit_word(units, tens))
    return words


def _unit_word(units: int, tens: int) -> str:
    if units == 1 and tens >= 2:
        return "mốt"
    if units == 4 and tens >= 2:
        return "tư"
    if units == 5 and tens >= 1:
        return "lăm"
    return _DIGITS[units]


def parse_words(text: str) -> int:
    """Đọc chữ tiếng Việt thành số tiền.

    Raises:
        AmountWordsParseError: rỗng, có từ lạ, sai thứ tự (VD "hai mười", "trăm hai") hoặc ngoài phạm vi.
    """
    normalized = unicodedata.normalize("NFC", text).lower()
    normalized = re.sub(r"[.,;:\-/()]", " ", normalized)
    normalized = " ".join(normalized.split())
    normalized = _TRAILING.sub("", f" {normalized}").strip()
    words = normalized.split()
    if not words:
        raise AmountWordsParseError(f"Không có số tiền bằng chữ: {text!r}")
    try:
        value = _Parser().parse(words)
    except AmountWordsParseError as error:
        raise AmountWordsParseError(f"{error}: {text!r}") from None
    if value >= MAX_EXCLUSIVE:
        raise AmountWordsParseError(f"Ngoài phạm vi: {text!r}")
    return value


class _Parser:
    """Đọc từng nhóm < 1000 theo thứ tự trăm → chục → đơn vị, rồi nhân với hàng (nghìn, triệu, tỷ)."""

    def __init__(self) -> None:
        self.total = 0
        self.last_scale = MAX_EXCLUSIVE
        self._reset_group()

    def _reset_group(self) -> None:
        self.group = 0
        self.pending: int | None = None
        self.has_hundreds = False
        self.has_tens = False
        self.has_units = False
        self.group_started = False

    def parse(self, words: list[str]) -> int:
        for word in words:
            self._consume(word)
        self._flush_units()
        if not self.group_started and self.total == 0:
            raise AmountWordsParseError("Không có chữ số")
        return self.total + self.group

    def _consume(self, word: str) -> None:
        if word in _DIGIT_WORDS:
            if self.pending is not None:
                raise AmountWordsParseError(f"Hai chữ số liền nhau trước {word!r}")
            self.pending = _DIGIT_WORDS[word]
            self.group_started = True
        elif word == "trăm":
            if self.pending is None or self.has_hundreds or self.has_tens or self.has_units:
                raise AmountWordsParseError("'trăm' sai vị trí")
            self.group += self.pending * 100
            self.pending = None
            self.has_hundreds = True
        elif word == "mươi":
            if self.pending is None or self.pending < 2 or self.has_tens or self.has_units:
                raise AmountWordsParseError("'mươi' sai vị trí")
            self.group += self.pending * 10
            self.pending = None
            self.has_tens = True
        elif word == "mười":
            if self.pending is not None or self.has_tens or self.has_units:
                raise AmountWordsParseError("'mười' sai vị trí")
            self.group += 10
            self.has_tens = True
            self.group_started = True
        elif word in ("linh", "lẻ"):
            if self.pending is not None or self.has_tens or self.has_units:
                raise AmountWordsParseError(f"{word!r} sai vị trí")
            self.has_tens = True
        elif word in _SCALE_WORDS:
            self._close_group(_SCALE_WORDS[word])
        else:
            raise AmountWordsParseError(f"Từ lạ {word!r}")

    def _flush_units(self) -> None:
        if self.pending is None:
            return
        if self.has_units:
            raise AmountWordsParseError("Thừa chữ số hàng đơn vị")
        self.group += self.pending
        self.pending = None
        self.has_units = True

    def _close_group(self, scale: int) -> None:
        self._flush_units()
        if not self.group_started or scale >= self.last_scale:
            raise AmountWordsParseError("Hàng nghìn/triệu/tỷ sai vị trí")
        self.total += self.group * scale
        self.last_scale = scale
        self._reset_group()
