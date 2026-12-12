"""Tiêu chí hoàn thành tuần 5 bằng số (thiết kế OCR, mục 6.1), kiểm tự động trong CI.

Build tập golden và tập hiệu chỉnh 300 hóa đơn ở chế độ `--no-render` (không cần trình duyệt), chạy
bộ chấm với các extractor giả và so với ngưỡng đã chốt.
"""

import pytest

from evals.datagen.build import DatasetSet, build
from evals.datagen.spec import TamperKind
from evals.ocr.dataset import EvalDataset, answers, load_dataset
from evals.ocr.expectations import DETECTABLE
from evals.ocr.metrics import ALL, CRITICAL_FIELDS, Summary, is_leaked, summarize_by_profile
from evals.ocr.runner import RunResult, run_sync
from insurbank_ai.infrastructure.einvoice.json_registry import JsonEInvoiceRegistry
from insurbank_ai.infrastructure.fakes.fake_vision_extractor import FakeProfile, FakeVisionExtractor

MONEY_FIELDS = ("subtotal", "vat_amount", "total_amount", "line_items.amount", "line_items.unit_price")


@pytest.fixture(scope="module")
def datasets(tmp_path_factory: pytest.TempPathFactory) -> dict[str, EvalDataset]:
    out = tmp_path_factory.mktemp("week5")
    return {
        name: load_dataset(build(dataset, seed=20261115, count=300, out=out, render=False).directory)
        for name, dataset in (("golden", DatasetSet.GOLDEN), ("calibration", DatasetSet.CALIBRATION))
    }


def _run(dataset: EvalDataset, profile: FakeProfile, *, lookup: bool = True) -> RunResult:
    extractor = FakeVisionExtractor(answers(dataset), profile, seed=20261115)
    verifier = JsonEInvoiceRegistry(dataset.directory / "einvoice_registry.json") if lookup else None
    return run_sync(dataset, extractor, extractor.extractor_id, verifier=verifier)


def _overall(dataset: EvalDataset, profile: FakeProfile) -> Summary:
    return summarize_by_profile(_run(dataset, profile).outcomes)[ALL]


@pytest.mark.parametrize("name", ["golden", "calibration"])
def test_perfect_extractor_meets_every_target(name: str, datasets: dict[str, EvalDataset]) -> None:
    for group, s in summarize_by_profile(_run(datasets[name], FakeProfile.PERFECT).outcomes).items():
        assert s.errors == 0, group
        assert s.document_accuracy.hits == s.document_accuracy.total, group
        assert all(r.hits == r.total for r in s.field_accuracy.values()), group
        assert all(k.caught == k.documents and k.unexpected_codes == 0 for k in s.kinds.values()), group
        assert s.false_positive_documents == 0, group
        assert s.leaked_documents == 0, group


def test_calibration_covers_every_detectable_kind(datasets: dict[str, EvalDataset]) -> None:
    s = _overall(datasets["calibration"], FakeProfile.PERFECT)
    assert set(s.kinds) == DETECTABLE
    assert s.not_yet_detectable == {}  # bộ hiệu chỉnh không có H3; UNKNOWN_TAX_CODE nay đã có bước tra cứu


def test_words_copy_digits_leak_is_visible(datasets: dict[str, EvalDataset]) -> None:
    """Lỗi kiểu CARLAR lọt qua kiểm tra cứng; bộ chấm phải nhìn thấy, nếu không chính bộ chấm sai.

    Chạy không tra cứu (`lookup=False`) để đo riêng bộ kiểm tra cứng của tuần 5.
    """
    result = _run(datasets["calibration"], FakeProfile.WORDS_COPY_DIGITS, lookup=False)
    s = summarize_by_profile(result.outcomes)[ALL]
    words = s.kinds[TamperKind.AMOUNT_WORDS_DIGITS]
    assert words.caught < words.documents
    assert s.leaked_documents > 0
    leaked_kinds = {kind for o in result.outcomes if is_leaked(o) for kind in o.document.spec.labels.kinds}
    assert TamperKind.AMOUNT_WORDS_DIGITS in leaked_kinds


def test_words_copy_digits_is_caught_by_einvoice_lookup(datasets: dict[str, EvalDataset]) -> None:
    """Bộ sinh sửa cả tổng bằng số nên sổ đăng ký (giữ tổng gốc) lệch: tra cứu bịt lỗ hổng CARLAR."""
    s = _overall(datasets["calibration"], FakeProfile.WORDS_COPY_DIGITS)
    words = s.kinds[TamperKind.AMOUNT_WORDS_DIGITS]
    assert words.caught == words.documents
    assert s.leaked_documents == 0


@pytest.mark.parametrize("name", ["golden", "calibration"])
def test_drop_diacritics_hurts_names_not_money(name: str, datasets: dict[str, EvalDataset]) -> None:
    s = _overall(datasets[name], FakeProfile.DROP_DIACRITICS)
    for field in ("buyer_name", "seller_name"):
        assert s.field_accuracy[field].hits < s.field_accuracy[field].total, field
    for field in MONEY_FIELDS:
        assert s.field_accuracy[field].hits == s.field_accuracy[field].total, field


def test_missing_fields_never_leak(datasets: dict[str, EvalDataset]) -> None:
    s = _overall(datasets["calibration"], FakeProfile.MISSING_FIELDS)
    assert s.leaked_documents == 0
    assert s.document_accuracy.hits < s.document_accuracy.total


def test_critical_field_list_matches_design() -> None:
    assert CRITICAL_FIELDS == (
        "invoice_symbol",
        "invoice_no",
        "issue_date",
        "seller_tax_code",
        "buyer_name",
        "subtotal",
        "vat_amount",
        "total_amount",
        "amount_in_words",
    )
