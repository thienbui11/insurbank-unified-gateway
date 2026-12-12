"""Metric trên vài tài liệu dựng tay; mọi con số kỳ vọng tính bằng tay từ đặc tả golden.

H1: hóa đơn sạch 5 dòng, tổng 21.838.000. H4: TOTAL_OVERWRITE. H3: chỉ DUPLICATE_INVOICE_NO.
"""

import unicodedata
from collections.abc import Callable
from dataclasses import replace
from decimal import Decimal

from evals.datagen.spec import QualityProfile, TamperKind
from evals.ocr.metrics import (
    ALL,
    EXTRA_FIELDS,
    Ratio,
    is_leaked,
    same,
    summarize,
    summarize_by_profile,
    words_same_value,
)
from evals.ocr.runner import DocumentOutcome
from insurbank_ai.domain.invoice.validation import Finding, FindingCode

Outcome = Callable[..., DocumentOutcome]


def test_perfect_clean_document_is_fully_correct_and_silent(outcome: Outcome) -> None:
    s = summarize([outcome("H1")])
    assert s.document_accuracy == Ratio(1, 1)
    assert s.field_accuracy["line_items.amount"] == Ratio(5, 5)
    assert (s.clean_documents, s.false_positive_documents, s.caught_read_errors) == (1, 0, 0)
    assert s.leak == Ratio(0, 1)


def test_misread_name_that_validator_cannot_see_is_leaked(outcome: Outcome) -> None:
    h1 = outcome("H1")
    misread = outcome("H1", read=replace(h1.document.truth, buyer_name="Nguyen Minh Anh"))
    s = summarize([misread])
    assert misread.findings == ()
    assert s.field_accuracy["buyer_name"] == Ratio(0, 1)
    assert s.field_accuracy["total_amount"] == Ratio(1, 1)
    assert s.document_accuracy == Ratio(0, 1)
    assert s.leak == Ratio(1, 1)
    assert is_leaked(misread)


def test_finding_caused_by_misread_counts_as_caught_not_false_positive(outcome: Outcome) -> None:
    truth = outcome("H1").document.truth
    misread = outcome("H1", read=replace(truth, total_amount=Decimal(81_838_000)))
    s = summarize([misread])
    assert misread.findings
    assert (s.false_positive_documents, s.caught_read_errors, s.silent_documents) == (0, 1, 0)


def test_finding_on_correctly_read_clean_document_is_false_positive(outcome: Outcome) -> None:
    perfect = outcome("H1")
    bogus = Finding(FindingCode.DATE_INCONSISTENT, "issue_date", None, None, "giả")
    s = summarize([DocumentOutcome(perfect.document, perfect.extraction, (bogus,))])
    assert (s.false_positive_documents, s.false_positive_codes) == (1, 1)


def test_tampered_document_caught_with_no_unexpected_code(outcome: Outcome) -> None:
    s = summarize([outcome("H4")])
    stats = s.kinds[TamperKind.TOTAL_OVERWRITE]
    assert (stats.documents, stats.caught, stats.unexpected_codes) == (1, 1, 0)
    assert s.clean_documents == 0
    assert s.leak == Ratio(0, 0)


def test_unexpected_code_is_counted_but_still_caught(outcome: Outcome) -> None:
    h4 = outcome("H4")
    extra = Finding(FindingCode.DATE_INCONSISTENT, "issue_date", None, None, "thêm")
    s = summarize([DocumentOutcome(h4.document, h4.extraction, (*h4.findings, extra))])
    assert s.kinds[TamperKind.TOTAL_OVERWRITE].caught == 1
    assert s.kinds[TamperKind.TOTAL_OVERWRITE].unexpected_codes == 1


def test_silent_tampered_document_is_missed_and_leaked(outcome: Outcome) -> None:
    h4 = outcome("H4")
    silenced = DocumentOutcome(h4.document, h4.extraction, ())
    s = summarize([silenced])
    assert s.kinds[TamperKind.TOTAL_OVERWRITE].recall == Ratio(0, 1)
    assert s.leak == Ratio(1, 1)


def test_kind_without_detector_is_reported_apart(outcome: Outcome) -> None:
    s = summarize([outcome("H3"), outcome("H1")])
    assert s.not_yet_detectable == {TamperKind.DUPLICATE_INVOICE_NO: 1}
    assert s.clean_documents == 1
    assert s.leak == Ratio(0, 1)


def test_extractor_error_counts_every_field_wrong_and_skips_safety(outcome: Outcome) -> None:
    s = summarize([outcome("H1", error="TimeoutError: quá hạn")])
    assert s.errors == 1
    assert s.document_accuracy == Ratio(0, 1)
    assert s.field_accuracy["line_items.amount"] == Ratio(0, 5)
    assert (s.clean_documents, s.silent_documents) == (0, 0)


def test_extra_and_missing_lines_count_as_wrong(outcome: Outcome) -> None:
    truth = outcome("H1").document.truth
    extra = replace(truth, line_items=(*truth.line_items, truth.line_items[0]))
    fewer = replace(truth, line_items=truth.line_items[:3])
    s_extra = summarize([outcome("H1", read=extra)])
    s_fewer = summarize([outcome("H1", read=fewer)])
    assert s_extra.field_accuracy["line_count"] == Ratio(0, 1)
    assert s_extra.field_accuracy["line_items.amount"] == Ratio(5, 6)
    assert s_fewer.field_accuracy["line_items.quantity"] == Ratio(3, 5)


def test_text_compare_normalizes_unicode_and_spaces() -> None:
    assert same("Nguyễn Minh Anh", unicodedata.normalize("NFD", "Nguyễn  Minh Anh "))
    assert not same("Nguyễn Minh Anh", "Nguyen Minh Anh")
    assert same(Decimal("21838000"), Decimal("21838000.00"))
    assert not same("12", None)


def test_summary_is_split_by_quality_profile(outcome: Outcome) -> None:
    groups = summarize_by_profile(
        [outcome("H1", profile=QualityProfile.CLEAN), outcome("H4", profile=QualityProfile.POOR)]
    )
    assert list(groups) == [ALL, "CLEAN", "POOR"]
    assert groups[ALL].documents == 2
    assert groups["POOR"].kinds[TamperKind.TOTAL_OVERWRITE].caught == 1


def test_amount_in_words_synonym_counts_as_correct(outcome: Outcome) -> None:
    truth = outcome("H1").document.truth
    assert truth.amount_in_words is not None
    synonym = truth.amount_in_words.replace("mốt", "một").replace("nghìn", "ngàn")
    swapped = truth.amount_in_words.replace("nghìn", "ngàn").replace("một", "mốt")
    assert synonym != truth.amount_in_words or swapped != truth.amount_in_words
    for words in (synonym, swapped):
        s = summarize([outcome("H1", read=replace(truth, amount_in_words=words))])
        assert s.field_accuracy["amount_in_words"] == Ratio(1, 1)
        assert s.document_accuracy == Ratio(1, 1)


def test_literal_mismatch_reported_in_extra_field(outcome: Outcome) -> None:
    truth = outcome("H1").document.truth
    assert truth.amount_in_words is not None
    words = truth.amount_in_words.replace("nghìn", "ngàn")
    assert words != truth.amount_in_words
    s = summarize([outcome("H1", read=replace(truth, amount_in_words=words))])
    assert s.field_accuracy["amount_in_words_literal"] == Ratio(0, 1)
    assert s.field_accuracy["amount_in_words"] == Ratio(1, 1)
    assert "amount_in_words_literal" in EXTRA_FIELDS


def test_unparseable_words_on_either_side_is_wrong() -> None:
    assert not words_same_value("không phải số tiền", "hai mươi triệu đồng")
    assert not words_same_value("hai mươi triệu đồng", "không phải số tiền")
    assert not words_same_value("xyz", "xyz")
    assert not words_same_value("", "")
    assert not words_same_value("hai mươi triệu đồng", None)
    assert words_same_value(None, None)


def test_confidence_fields_equal_eval_critical_fields() -> None:
    """Hai danh sách phải giống hệt về giá trị lẫn thứ tự: độ tin cậy đo đúng các trường eval chấm."""
    from evals.ocr.metrics import CRITICAL_FIELDS
    from insurbank_ai.domain.invoice.confidence import CONFIDENCE_FIELDS

    assert CONFIDENCE_FIELDS == CRITICAL_FIELDS
