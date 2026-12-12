import random
import struct
import zlib
from io import BytesIO

import pytest

from insurbank_ai.application.ocr.data_class import DataClass, read_data_class

_SIGNATURE = b"\x89PNG\r\n\x1a\n"


def _chunk(kind: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))


def _png(chunks: list[tuple[bytes, bytes]]) -> bytes:
    return _SIGNATURE + b"".join(_chunk(kind, data) for kind, data in chunks)


_IHDR = (b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 0, 0, 0, 0))
_IDAT = (b"IDAT", zlib.compress(b"\x00\x00"))
_IEND = (b"IEND", b"")


def test_png_with_synthetic_text_chunk_is_synthetic() -> None:
    png = _png([_IHDR, (b"tEXt", b"data_class\x00SYNTHETIC"), _IDAT, _IEND])
    assert read_data_class(png) is DataClass.SYNTHETIC


def test_png_with_other_value_is_unmarked() -> None:
    png = _png([_IHDR, (b"tEXt", b"data_class\x00REAL"), _IDAT, _IEND])
    assert read_data_class(png) is DataClass.UNMARKED


def test_png_without_text_chunk_is_unmarked() -> None:
    assert read_data_class(_png([_IHDR, _IDAT, _IEND])) is DataClass.UNMARKED


def test_text_chunk_after_idat_is_still_read() -> None:
    png = _png([_IHDR, _IDAT, (b"tEXt", b"doc_id\x00x"), (b"tEXt", b"data_class\x00SYNTHETIC"), _IEND])
    assert read_data_class(png) is DataClass.SYNTHETIC


def test_text_chunk_after_iend_is_ignored() -> None:
    png = _png([_IHDR, _IDAT, _IEND, (b"tEXt", b"data_class\x00SYNTHETIC")])
    assert read_data_class(png) is DataClass.UNMARKED


def test_real_then_synthetic_is_unmarked() -> None:
    png = _png([_IHDR, (b"tEXt", b"data_class\x00REAL"), (b"tEXt", b"data_class\x00SYNTHETIC"), _IDAT, _IEND])
    assert read_data_class(png) is DataClass.UNMARKED


def test_synthetic_then_real_is_unmarked() -> None:
    png = _png([_IHDR, (b"tEXt", b"data_class\x00SYNTHETIC"), _IDAT, (b"tEXt", b"data_class\x00REAL"), _IEND])
    assert read_data_class(png) is DataClass.UNMARKED


def test_other_keyword_with_synthetic_value_is_unmarked() -> None:
    png = _png([_IHDR, (b"tEXt", b"note\x00SYNTHETIC"), _IDAT, _IEND])
    assert read_data_class(png) is DataClass.UNMARKED


def test_jpeg_and_garbage_and_truncated_png_are_unmarked() -> None:
    full = _png([_IHDR, (b"tEXt", b"data_class\x00SYNTHETIC"), _IDAT, _IEND])
    truncated_mid_chunk = full[: len(_SIGNATURE) + 25 + 12]
    for blob in (b"\xff\xd8\xff\xe0" + b"\x00" * 32, b"", b"\x00" * 7, _SIGNATURE, truncated_mid_chunk):
        assert read_data_class(blob) is DataClass.UNMARKED


def test_oversized_chunk_length_does_not_raise() -> None:
    blob = _SIGNATURE + struct.pack(">I", 0xFFFFFFFF) + b"tEXt" + b"data_class\x00SYNTHETIC"
    assert read_data_class(blob) is DataClass.UNMARKED


@pytest.mark.render
def test_real_datagen_png_is_synthetic() -> None:
    from PIL import Image

    from evals.datagen.degrade import degrade
    from evals.datagen.spec import QualityProfile

    source = BytesIO()
    Image.new("RGB", (64, 64), "white").save(source, format="PNG")
    png = degrade(
        source.getvalue(),
        QualityProfile.CLEAN,
        random.Random(1),
        metadata={"data_class": "SYNTHETIC", "doc_id": "test"},
    )
    assert read_data_class(png) is DataClass.SYNTHETIC
