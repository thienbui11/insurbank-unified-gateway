"""Điều khoản quy tắc bảo hiểm và bộ đọc Markdown (thiết kế tuần 7, mục 5.2).

Chỉ dùng thư viện chuẩn. Hàm `normalize_text` và `tokenize` dùng chung cho **cả hai phía** (nạp điều
khoản và câu hỏi), nên câu hỏi không dấu vẫn khớp điều khoản có dấu.
"""

import hashlib
import re
import unicodedata
from dataclasses import dataclass
from datetime import date
from typing import Final

CLAUSE_CODE_PATTERN: Final = re.compile(r"^(SK|XE)-\d+\.\d+$")
_CODE_IN_TEXT: Final = re.compile(r"\b(?:sk|xe)-\d+\.\d+\b")
_TOKEN: Final = re.compile(r"[a-z0-9]+")
_REQUIRED_KEYS: Final = ("product", "version", "effective_from")


class ClauseParseError(ValueError):
    """File quy tắc sai định dạng. Không bỏ qua im lặng: điều khoản mất sẽ không bao giờ được trích."""


@dataclass(frozen=True)
class Clause:
    product: str
    product_version: str
    clause_id: str
    title: str
    text: str
    effective_from: date

    @property
    def content_hash(self) -> str:
        """SHA-256 của `title` + `text`: điều khoản đã phát hành là bất biến, đổi nội dung = phiên bản mới."""
        return hashlib.sha256(f"{self.title}\n{self.text}".encode()).hexdigest()

    @property
    def search_text(self) -> str:
        """Văn bản đã chuẩn hóa để lập chỉ mục full-text (cùng hàm với phía câu hỏi)."""
        return " ".join(tokenize(f"{self.title} {self.text}"))


def normalize_text(text: str) -> str:
    """NFC, bỏ dấu (kể cả đ → d), chữ thường. Cùng quy ước chuẩn hóa với Fraud Score."""
    composed = unicodedata.normalize("NFC", text)
    decomposed = unicodedata.normalize("NFD", composed)
    stripped = "".join(ch for ch in decomposed if not unicodedata.combining(ch))
    return stripped.replace("đ", "d").replace("Đ", "D").lower()


def tokenize(text: str) -> list[str]:
    """Âm tiết ASCII sau chuẩn hóa.

    Mọi ký tự ngoài [a-z0-9] là dấu ngăn, nên "100.000.000" thành "100", "000", "000": tách như vậy để
    bộ tách từ của PostgreSQL (cấu hình `simple`) và Python cho cùng token. Token toàn số 0 bị bỏ vì
    khớp mọi con số tiền và không mang nghĩa.
    """
    return [t for t in _TOKEN.findall(normalize_text(text)) if t.strip("0")]


def extract_clause_codes(query: str) -> list[str]:
    """Mã điều khoản xuất hiện trong câu hỏi (không phân biệt hoa thường), theo thứ tự, không trùng."""
    seen: dict[str, None] = {}
    for match in _CODE_IN_TEXT.finditer(normalize_text(query)):
        seen.setdefault(match.group(0).upper(), None)
    return list(seen)


def parse_clauses(markdown: str) -> list[Clause]:
    """Đọc một file quy tắc: front matter (`product`, `version`, `effective_from`) rồi `### <MÃ> <tiêu đề>`.

    Nội dung mỗi điều khoản kéo tới heading kế tiếp (mọi cấp). Mã trùng, thiếu front matter, mã sai dạng,
    điều khoản rỗng đều báo `ClauseParseError`.
    """
    lines = markdown.lstrip("\ufeff").splitlines()
    meta, body_start = _parse_front_matter(lines)
    version = meta["version"]
    product = meta["product"]
    try:
        effective_from = date.fromisoformat(meta["effective_from"])
    except ValueError as exc:
        raise ClauseParseError(f"effective_from không phải ngày ISO: {meta['effective_from']!r}") from exc

    clauses: list[Clause] = []
    seen: set[str] = set()
    current: tuple[str, str] | None = None
    buffer: list[str] = []

    def flush() -> None:
        if current is None:
            return
        code, title = current
        text = "\n".join(buffer).strip()
        if not title or not text:
            raise ClauseParseError(f"Điều khoản {code} thiếu tiêu đề hoặc nội dung")
        clauses.append(Clause(product, version, code, title, text, effective_from))

    for line in lines[body_start:]:
        if not line.startswith("#"):
            buffer.append(line)
            continue
        flush()
        buffer = []
        current = None
        if line.startswith("### "):
            code, _, title = line[4:].strip().partition(" ")
            if not CLAUSE_CODE_PATTERN.match(code):
                raise ClauseParseError(f"Sai dạng mã điều khoản: {code!r} (cần SK|XE-<số>.<số>)")
            if code.split("-")[0] != version.split("-")[0]:
                raise ClauseParseError(f"Điều khoản {code} không thuộc phiên bản {version}")
            if code in seen:
                raise ClauseParseError(f"Mã điều khoản trùng trong một file: {code}")
            seen.add(code)
            current = (code, title.strip())
    flush()

    if not clauses:
        raise ClauseParseError("File không có điều khoản nào (### <MÃ> <tiêu đề>)")
    return clauses


def _parse_front_matter(lines: list[str]) -> tuple[dict[str, str], int]:
    if not lines or lines[0].strip() != "---":
        raise ClauseParseError("Thiếu front matter (--- ở dòng đầu)")
    meta: dict[str, str] = {}
    for index in range(1, len(lines)):
        line = lines[index]
        if line.strip() == "---":
            missing = [k for k in _REQUIRED_KEYS if not meta.get(k)]
            if missing:
                raise ClauseParseError(f"Front matter thiếu khóa: {', '.join(missing)}")
            return meta, index + 1
        key, sep, value = line.partition(":")
        if sep:
            meta[key.strip()] = value.strip()
    raise ClauseParseError("Front matter không đóng (thiếu --- thứ hai)")
