"""Che PII trong văn bản tự do trước khi gửi LLM (ADR-0016, bất biến 8 của CLAUDE.md) và khi rời service.

Chỉ che những gì nhận ra được bằng mẫu: email, số điện thoại Việt Nam, số CCCD kể cả khi in tách nhóm, dãy
từ 9 chữ số liền nhau (CMND 9 số, số tài khoản). Số giấy tờ mà model đã đọc được ở ô riêng thì che dù in
cách nào (`known`). Tên người và địa chỉ **không** che được bằng regex; vì vậy adapter thẩm định không bao
giờ gửi tên người mua, mã số thuế hay biển số, chỉ gửi văn bản tự do đã qua hàm này (thiết kế tuần 8, mục 7).

Giữ nguyên số tiền có dấu chấm (`21.838.000`) hay có đơn vị (`500000000 đồng`), ngày `03/11/2026`, mã ICD
`J02.9`, liều thuốc: người duyệt và LLM cần chúng, và chúng không định danh ai. Hàm lũy đẳng: nhãn thay thế
không chứa số.
"""

import re
from typing import Final

_ID_LABEL: Final = "[ID_NUMBER]"
_EMAIL = re.compile(r"[\w.+-]+@[\w-]+(?:\.[\w-]+)+")
# CCCD: 12 chữ số, luôn bắt đầu bằng 0 (mã tỉnh 001-096) nên không nhầm với số tiền có dấu chấm.
# Lookbehind `[0-9][.,]` để không cắn vào giữa một số tiền như `1.000.090.123.456`.
_CITIZEN_ID = re.compile(
    r"(?<![0-9])(?<![0-9][.,])0(?:[0-9]{2}(?:[ .-]?[0-9]{3}){3}|[0-9]{3}(?:[ .-][0-9]{4}){2})(?![0-9])"
)
# Di động/cố định VN: 0 hoặc +84, rồi 9 chữ số, cho phép cách bằng khoảng trắng, chấm, gạch.
# Lookbehind loại `.`/chữ số để không cắn vào giữa số tiền như `100.090.123.456`.
_PHONE = re.compile(r"(?<![\w.])(?:\+84[ .-]?|0)[0-9]{2}(?:[ .-]?[0-9]){7}(?!\w)")
# Dãy dài liền nhau, trừ khi ghi rõ là tiền. Dính vào chữ (`CCCD0999...`) vẫn che.
_LONG_DIGITS = re.compile(
    r"(?<![0-9])(?![1-9][0-9]*\s*(?:đồng|đ|vnđ|vnd)(?!\w))[0-9]{9,}(?![0-9])", re.IGNORECASE
)
_MIN_KNOWN_LENGTH: Final = 8
"""Hộ chiếu Việt Nam có 8 ký tự. Ngắn hơn thì là model đọc sai, che theo nó sẽ xóa nhầm số khác."""


def mask_pii(text: str, known: str | None = None) -> str:
    """Trả về `text` với email, số điện thoại, số định danh/tài khoản thay bằng nhãn.

    `known`: số giấy tờ đã đọc được ở ô riêng của hóa đơn.
    """
    text = _EMAIL.sub("[EMAIL]", text)
    characters = [c for c in known or "" if c.isalnum()]
    if len(characters) >= _MIN_KNOWN_LENGTH:
        spaced = r"[\W_]{0,2}".join(re.escape(c) for c in characters)
        text = re.sub(rf"(?<![0-9]){spaced}(?![0-9])", _ID_LABEL, text, flags=re.IGNORECASE)
    text = _CITIZEN_ID.sub(_ID_LABEL, text)
    text = _PHONE.sub("[PHONE]", text)
    return _LONG_DIGITS.sub(_ID_LABEL, text)
