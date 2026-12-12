"""Đọc nhãn `data_class` trong ảnh PNG (ADR-0009: chỉ ảnh giả lập mới được gửi lên Gemini).

Bộ sinh dữ liệu tuần 5 ghi tEXt `data_class=SYNTHETIC` vào PNG. Hàm này chỉ dùng thư viện chuẩn
(không Pillow) và **không bao giờ ném lỗi**: ảnh hỏng, cắt cụt hay không phải PNG đều là `UNMARKED`,
tức là không được coi là dữ liệu giả lập (an toàn theo hướng từ chối gửi ra ngoài).
"""

import struct
from enum import StrEnum
from typing import Final

_PNG_SIGNATURE: Final = b"\x89PNG\r\n\x1a\n"
_KEYWORD: Final = b"data_class"
_SYNTHETIC: Final = b"SYNTHETIC"
_CHUNK_HEADER: Final = struct.Struct(">I4s")


class DataClass(StrEnum):
    SYNTHETIC = "SYNTHETIC"
    UNMARKED = "UNMARKED"


def read_data_class(image: bytes) -> DataClass:
    """Trả `SYNTHETIC` nếu PNG có tEXt `data_class` = `SYNTHETIC`, ngược lại `UNMARKED`."""
    try:
        return _scan(image)
    except Exception:  # hợp đồng của hàm: không bao giờ ném lỗi
        return DataClass.UNMARKED


def _scan(image: bytes) -> DataClass:
    if not image.startswith(_PNG_SIGNATURE):
        return DataClass.UNMARKED
    synthetic = False
    offset = len(_PNG_SIGNATURE)
    while offset + _CHUNK_HEADER.size <= len(image):
        length, kind = _CHUNK_HEADER.unpack_from(image, offset)
        start = offset + _CHUNK_HEADER.size
        end = start + length
        if end + 4 > len(image):  # dữ liệu hoặc CRC bị cắt cụt
            return DataClass.UNMARKED
        if kind == b"tEXt":
            keyword, separator, value = image[start:end].partition(b"\x00")
            if separator and keyword == _KEYWORD:
                if value != _SYNTHETIC:  # từ chối khi có nhãn mâu thuẫn, bất kể thứ tự chunk
                    return DataClass.UNMARKED
                synthetic = True
        elif kind == b"IEND":
            break
        offset = end + 4  # bỏ qua CRC
    return DataClass.SYNTHETIC if synthetic else DataClass.UNMARKED
