"""Chuỗi dự phòng chỉ chuyển khi extractor chính KHÔNG KHẢ DỤNG, không bao giờ vì chất lượng."""

import struct
import zlib

import pytest

from insurbank_ai.application.ports.vision import (
    ExtractionResult,
    ExtractionUnparseable,
    ExtractorUnavailable,
    UnavailableReason,
)
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType
from insurbank_ai.infrastructure.llm.fallback import FALLBACK_REASONS, FallbackVisionExtractor


def _chunk(kind: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))


def _png(label: bytes | None) -> bytes:
    ihdr = struct.pack(">IIBBBBB", 1, 1, 8, 2, 0, 0, 0)
    out = b"\x89PNG\r\n\x1a\n" + _chunk(b"IHDR", ihdr)
    if label is not None:
        out += _chunk(b"tEXt", b"data_class\x00" + label)
    return out + _chunk(b"IDAT", zlib.compress(b"\x00\x00\x00\x00")) + _chunk(b"IEND", b"")


SYNTHETIC = _png(b"SYNTHETIC")
UNMARKED = _png(None)


class StubExtractor:
    def __init__(self, extractor_id: str, error: Exception | None = None) -> None:
        self.extractor_id = extractor_id
        self.error = error
        self.calls = 0

    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult:
        self.calls += 1
        if self.error is not None:
            raise self.error
        return ExtractionResult(
            extraction=InvoiceExtraction(invoice_type=invoice_type),
            extractor_id=self.extractor_id,
            raw_output="{}",
        )


async def test_synthetic_uses_primary_when_it_answers() -> None:
    primary, local = StubExtractor("gemini"), StubExtractor("ollama")

    result = await FallbackVisionExtractor(primary, local).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert result.extractor_id == "gemini"
    assert result.fallback_reason is None
    assert (primary.calls, local.calls) == (1, 0)


@pytest.mark.parametrize(
    ("reason", "expected"),
    [
        (UnavailableReason.RATE_LIMITED, "GEMINI_RATE_LIMITED"),
        (UnavailableReason.SERVER_ERROR, "GEMINI_UNAVAILABLE"),
        (UnavailableReason.TIMEOUT, "GEMINI_UNAVAILABLE"),
        (UnavailableReason.CONNECTION, "GEMINI_UNAVAILABLE"),
        (UnavailableReason.NOT_CONFIGURED, "GEMINI_UNAVAILABLE"),
        (UnavailableReason.AUTH, "GEMINI_AUTH"),
        (UnavailableReason.BLOCKED, "GEMINI_BLOCKED"),
    ],
)
async def test_each_unavailable_reason_falls_back_with_reason(
    reason: UnavailableReason, expected: str
) -> None:
    primary = StubExtractor("gemini", ExtractorUnavailable(reason, "x"))
    local = StubExtractor("ollama")

    result = await FallbackVisionExtractor(primary, local).extract(SYNTHETIC, InvoiceType.GARAGE)

    assert result.extractor_id == "ollama"
    assert result.fallback_reason == expected
    assert (primary.calls, local.calls) == (1, 1)


async def test_unparseable_from_primary_does_not_fall_back() -> None:
    primary = StubExtractor("gemini", ExtractionUnparseable("hỏng", "raw"))
    local = StubExtractor("ollama")

    with pytest.raises(ExtractionUnparseable):
        await FallbackVisionExtractor(primary, local).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert local.calls == 0


async def test_unparseable_from_primary_keeps_no_fallback_reason() -> None:
    error = ExtractionUnparseable("hỏng", "raw", extractor_id="gemini", model_version="g")
    primary = StubExtractor("gemini", error)

    with pytest.raises(ExtractionUnparseable) as caught:
        await FallbackVisionExtractor(primary, StubExtractor("ollama")).extract(
            SYNTHETIC, InvoiceType.HOSPITAL
        )

    assert caught.value is error
    assert caught.value.fallback_reason is None


@pytest.mark.parametrize(
    ("image", "primary_error", "expected"),
    [
        (SYNTHETIC, ExtractorUnavailable(UnavailableReason.RATE_LIMITED, "429"), "GEMINI_RATE_LIMITED"),
        (UNMARKED, None, "NOT_SYNTHETIC"),
    ],
)
async def test_unparseable_from_local_after_fallback_records_fallback_reason(
    image: bytes, primary_error: Exception | None, expected: str
) -> None:
    error = ExtractionUnparseable("hỏng", "raw", extractor_id="ollama", model_version="q", model_digest="d")
    primary = StubExtractor("gemini", primary_error)
    local = StubExtractor("ollama", error)

    with pytest.raises(ExtractionUnparseable) as caught:
        await FallbackVisionExtractor(primary, local).extract(image, InvoiceType.HOSPITAL)

    # Cùng một lỗi (không bọc lại), chỉ thêm lý do dự phòng; metadata của adapter giữ nguyên.
    assert caught.value is error
    assert caught.value.fallback_reason == expected
    assert (error.extractor_id, error.model_version, error.model_digest) == ("ollama", "q", "d")
    assert local.calls == 1


async def test_unmarked_goes_local_only_with_not_synthetic_reason() -> None:
    primary, local = StubExtractor("gemini"), StubExtractor("ollama")

    result = await FallbackVisionExtractor(primary, local).extract(UNMARKED, InvoiceType.HOSPITAL)

    assert result.extractor_id == "ollama"
    assert result.fallback_reason == "NOT_SYNTHETIC"
    assert (primary.calls, local.calls) == (0, 1)


async def test_unmarked_goes_local_only_even_when_local_fails() -> None:
    primary = StubExtractor("gemini")
    local = StubExtractor("ollama", ExtractorUnavailable(UnavailableReason.CONNECTION, "down"))

    with pytest.raises(ExtractorUnavailable):
        await FallbackVisionExtractor(primary, local).extract(UNMARKED, InvoiceType.HOSPITAL)

    assert primary.calls == 0


async def test_without_primary_synthetic_goes_local_with_no_reason() -> None:
    local = StubExtractor("ollama")

    result = await FallbackVisionExtractor(None, local).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert result.extractor_id == "ollama"
    assert result.fallback_reason is None
    assert local.calls == 1


async def test_without_primary_unmarked_goes_local_with_no_reason() -> None:
    local = StubExtractor("ollama")

    result = await FallbackVisionExtractor(None, local).extract(UNMARKED, InvoiceType.HOSPITAL)

    assert result.fallback_reason is None
    assert local.calls == 1


async def test_local_failure_after_primary_unavailable_propagates() -> None:
    primary = StubExtractor("gemini", ExtractorUnavailable(UnavailableReason.TIMEOUT, "x"))
    local = StubExtractor("ollama", ExtractorUnavailable(UnavailableReason.CONNECTION, "down"))

    with pytest.raises(ExtractorUnavailable) as caught:
        await FallbackVisionExtractor(primary, local).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert caught.value.reason is UnavailableReason.CONNECTION


class _ReadyCheckedExtractor(StubExtractor):
    def __init__(self) -> None:
        super().__init__("ollama")
        self.checked = 0

    async def check_ready(self) -> None:
        self.checked += 1


async def test_check_ready_delegates_to_local_only() -> None:
    primary, local = _ReadyCheckedExtractor(), _ReadyCheckedExtractor()
    await FallbackVisionExtractor(primary, local).check_ready()
    assert (primary.checked, local.checked) == (0, 1)


async def test_check_ready_is_noop_when_local_has_no_check() -> None:
    await FallbackVisionExtractor(None, StubExtractor("ollama")).check_ready()


def test_reasons_are_a_closed_set() -> None:
    """Nhãn số liệu và dashboard dựa vào đúng các giá trị này."""
    assert FALLBACK_REASONS == (
        "NOT_SYNTHETIC",
        "GEMINI_RATE_LIMITED",
        "GEMINI_UNAVAILABLE",
        "GEMINI_AUTH",
        "GEMINI_BLOCKED",
    )


@pytest.mark.parametrize("unavailable", list(UnavailableReason))
async def test_reports_fallback_reason_even_when_local_fails(unavailable: UnavailableReason) -> None:
    reasons: list[str] = []
    primary = StubExtractor("gemini", ExtractorUnavailable(unavailable, "x"))
    local = StubExtractor("ollama", ExtractorUnavailable(UnavailableReason.CONNECTION, "x"))

    with pytest.raises(ExtractorUnavailable):
        await FallbackVisionExtractor(primary, local, reasons.append).extract(SYNTHETIC, InvoiceType.HOSPITAL)

    assert len(reasons) == 1
    assert reasons[0] in FALLBACK_REASONS


async def test_reports_unmarked_image_as_fallback() -> None:
    reasons: list[str] = []
    chain = FallbackVisionExtractor(StubExtractor("gemini"), StubExtractor("ollama"), reasons.append)

    await chain.extract(UNMARKED, InvoiceType.HOSPITAL)

    assert reasons == ["NOT_SYNTHETIC"]


async def test_does_not_report_when_there_was_no_switch() -> None:
    reasons: list[str] = []
    local = StubExtractor("ollama")

    await FallbackVisionExtractor(StubExtractor("gemini"), local, reasons.append).extract(
        SYNTHETIC, InvoiceType.HOSPITAL
    )
    await FallbackVisionExtractor(None, local, reasons.append).extract(UNMARKED, InvoiceType.HOSPITAL)

    assert reasons == []
