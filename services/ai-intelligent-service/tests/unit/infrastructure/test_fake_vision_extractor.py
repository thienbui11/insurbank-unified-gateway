"""Extractor giả: tra đúng theo hash, mỗi hồ sơ lỗi làm đúng một việc và tất định theo seed."""

import hashlib
import json
from dataclasses import fields

import pytest

from evals.datagen import golden
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.validation import FindingCode, required_fields, validate
from insurbank_ai.domain.invoice.vi_money_words import to_words
from insurbank_ai.infrastructure.fakes.fake_vision_extractor import (
    FakeProfile,
    FakeVisionExtractor,
    UnknownImageError,
    strip_diacritics,
)

MONEY = ("subtotal", "vat_amount", "total_amount")


@pytest.fixture(scope="module")
def truths() -> dict[str, InvoiceExtraction]:
    return {spec.labels.case_id or spec.doc_id: spec.invoice for spec in golden.build_golden_specs()}


def _image(case_id: str) -> bytes:
    return f"image-{case_id}".encode()


def _extractor(
    truths: dict[str, InvoiceExtraction], profile: FakeProfile, seed: int = 0
) -> FakeVisionExtractor:
    answers = {hashlib.sha256(_image(case)).hexdigest(): truth for case, truth in truths.items()}
    return FakeVisionExtractor(answers, profile, seed)


async def _read(
    extractor: FakeVisionExtractor, truths: dict[str, InvoiceExtraction], case: str
) -> InvoiceExtraction:
    result = await extractor.extract(_image(case), truths[case].invoice_type)
    return result.extraction


async def test_perfect_returns_ground_truth_with_audit_trail(truths: dict[str, InvoiceExtraction]) -> None:
    extractor = _extractor(truths, FakeProfile.PERFECT)
    result = await extractor.extract(_image("H1"), truths["H1"].invoice_type)
    assert result.extraction == truths["H1"]
    assert result.extractor_id == "fake:PERFECT"
    assert json.loads(result.raw_output)["total_amount"] == "21838000"


async def test_should_refuse_unknown_image(truths: dict[str, InvoiceExtraction]) -> None:
    extractor = _extractor(truths, FakeProfile.PERFECT)
    with pytest.raises(UnknownImageError):
        await extractor.extract(b"not-in-table", truths["H1"].invoice_type)


def test_strip_diacritics_handles_d_with_stroke() -> None:
    assert strip_diacritics("Đỗ Quốc Phúc, đường Lê Lợi") == "Do Quoc Phuc, duong Le Loi"


async def test_drop_diacritics_changes_text_but_not_money(truths: dict[str, InvoiceExtraction]) -> None:
    truth = truths["H1"]
    read = await _read(_extractor(truths, FakeProfile.DROP_DIACRITICS), truths, "H1")
    assert read.buyer_name == strip_diacritics(truth.buyer_name or "") != truth.buyer_name
    assert read.seller_name != truth.seller_name
    assert read.invoice_no == truth.invoice_no
    assert all(getattr(read, name) == getattr(truth, name) for name in MONEY)
    assert [i.amount for i in read.line_items] == [i.amount for i in truth.line_items]


@pytest.mark.parametrize("case", golden.CASE_ORDER)
async def test_digit_swap_changes_leading_digit_of_one_money_field(
    case: str, truths: dict[str, InvoiceExtraction]
) -> None:
    truth = truths[case]
    read = await _read(_extractor(truths, FakeProfile.DIGIT_SWAP, seed=3), truths, case)
    before = [getattr(truth, n) for n in MONEY] + [i.amount for i in truth.line_items]
    after = [getattr(read, n) for n in MONEY] + [i.amount for i in read.line_items]
    changed = [(b, a) for b, a in zip(before, after, strict=True) if b != a]
    assert len(changed) == 1
    old, new = (str(int(v)) for v in changed[0])
    assert len(old) == len(new) and old[1:] == new[1:] and old[0] != new[0]


async def test_words_copy_digits_hides_h4_overwrite(truths: dict[str, InvoiceExtraction]) -> None:
    read = await _read(_extractor(truths, FakeProfile.WORDS_COPY_DIGITS), truths, "H4")
    assert read.amount_in_words == to_words(42_250_000)
    codes = {f.code for f in validate(read)}
    assert codes == {FindingCode.TOTAL_MISMATCH}  # chữ "khớp" số đã sửa: mất một tín hiệu


@pytest.mark.parametrize("case", golden.CASE_ORDER)
async def test_missing_fields_blanks_exactly_one_required_field(
    case: str, truths: dict[str, InvoiceExtraction]
) -> None:
    truth = truths[case]
    read = await _read(_extractor(truths, FakeProfile.MISSING_FIELDS, seed=1), truths, case)
    changed = [f.name for f in fields(truth) if getattr(truth, f.name) != getattr(read, f.name)]
    assert len(changed) == 1
    assert changed[0] in required_fields(truth.invoice_type)
    assert FindingCode.MISSING_REQUIRED_FIELD in {f.code for f in validate(read)}


@pytest.mark.parametrize("profile", list(FakeProfile))
async def test_profiles_are_deterministic_per_seed(
    profile: FakeProfile, truths: dict[str, InvoiceExtraction]
) -> None:
    first = [await _read(_extractor(truths, profile, seed=9), truths, case) for case in golden.CASE_ORDER]
    again = [await _read(_extractor(truths, profile, seed=9), truths, case) for case in golden.CASE_ORDER]
    assert first == again
