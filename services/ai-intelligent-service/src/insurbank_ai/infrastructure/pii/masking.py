"""Che PII trong văn bản tự do trước khi gửi LLM (ADR-0016, bất biến 8 của CLAUDE.md).

Chỉ che những gì nhận ra được bằng mẫu: email, số điện thoại Việt Nam, dãy từ 9 chữ số liền nhau
(CCCD 12 số, CMND 9 số, số tài khoản). Tên người và địa chỉ **không** che được bằng regex; vì vậy
adapter thẩm định không bao giờ gửi tên người mua, mã số thuế hay biển số, chỉ gửi văn bản tự do đã
qua hàm này (thiết kế tuần 8, mục 7).

Giữ nguyên số tiền có dấu chấm (`21.838.000`), ngày `03/11/2026`, mã ICD `J02.9`, liều thuốc: LLM
cần chúng để phân loại dòng, và chúng không định danh ai. Hàm lũy đẳng: nhãn thay thế không chứa số.
"""

import re

_EMAIL = re.compile(r"[\w.+-]+@[\w-]+(?:\.[\w-]+)+")
# Di động/cố định VN: 0 hoặc +84, rồi 9 chữ số, cho phép cách bằng khoảng trắng, chấm, gạch.
# Lookbehind loại `.`/chữ số để không cắn vào giữa số tiền như `100.090.123.456`.
_PHONE = re.compile(r"(?<![\w.])(?:\+84[ .-]?|0)[0-9]{2}(?:[ .-]?[0-9]){7}(?!\w)")
_LONG_DIGITS = re.compile(r"(?<![\w.])[0-9]{9,}(?!\w)")


def mask_pii(text: str) -> str:
    """Trả về `text` với email, số điện thoại, số định danh/tài khoản thay bằng nhãn."""
    text = _EMAIL.sub("[EMAIL]", text)
    text = _PHONE.sub("[PHONE]", text)
    return _LONG_DIGITS.sub("[ID_NUMBER]", text)
