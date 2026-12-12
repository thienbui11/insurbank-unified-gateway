"""Metric độ chính xác và độ an toàn (thiết kế OCR, mục 5.4 và 5.8). Hàm thuần trên kết quả chạy.

Định nghĩa (ghi lại trong `evals/README.md`):

- **Độ chính xác theo trường:** so với chữ in sau khi chuẩn hóa NFC và gộp khoảng trắng; tiền khớp
  tuyệt đối. Riêng `amount_in_words` so theo giá trị (`parse_words` hai bên bằng nhau; bên nào không
  parse được thì sai), còn `amount_in_words_literal` so nguyên văn và chỉ báo cáo.
  Dòng hàng so theo chỉ số; dòng thừa hoặc thiếu thì mọi trường của dòng đó tính sai.
- **Độ chính xác theo tài liệu:** mọi trường trọng yếu đều đúng.
- **Bắt được:** tài liệu giả mạo mà bộ kiểm tra báo ít nhất một mã trong `expected_codes`
  (nhãn của bộ kiểm tra cứng cộng mã tra cứu HĐĐT). Mã báo
  thêm ngoài danh sách đếm là "mã ngoài dự kiến".
- **FP:** mã báo trên tài liệu sạch mà extractor đọc **đúng hoàn toàn**. Nếu extractor đọc sai thì mã
  đó là bộ kiểm tra bắt được lỗi đọc, đếm riêng; đó là điều ta muốn chứ không phải báo nhầm.
- **Lọt qua:** trong các tài liệu bộ kiểm tra im lặng, số tài liệu có trường trọng yếu đọc sai hoặc
  mang giả mạo mà tuần 5 lẽ ra phải bắt được. Đây là metric quan trọng nhất.
- Tài liệu chỉ mang loại giả mạo chưa có bộ phát hiện (`DUPLICATE_INVOICE_NO`)
  không vào các metric an toàn; báo cáo ghi "chưa có bộ phát hiện". Tài liệu lỗi extractor cũng vậy,
  được đếm riêng.
"""

import unicodedata
from collections import Counter
from collections.abc import Iterable, Sequence
from dataclasses import dataclass
from typing import Final

from evals.datagen.spec import QualityProfile, TamperKind
from evals.ocr.expectations import DETECTABLE, expected_codes
from evals.ocr.runner import DocumentOutcome
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.vi_money_words import AmountWordsParseError, parse_words

CRITICAL_FIELDS: Final = (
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
LINE_FIELDS: Final = ("quantity", "unit_price", "amount")
EXTRA_FIELDS: Final = ("seller_name", "amount_in_words_literal")
"""Đo và báo cáo nhưng không tính vào độ chính xác tài liệu (tiêu chí 6.1 về mất dấu)."""
LINE_COUNT: Final = "line_count"
ALL: Final = "ALL"


@dataclass(frozen=True)
class Ratio:
    hits: int
    total: int

    @property
    def rate(self) -> float | None:
        return self.hits / self.total if self.total else None


@dataclass(frozen=True)
class KindStats:
    documents: int
    caught: int
    unexpected_codes: int

    @property
    def recall(self) -> Ratio:
        return Ratio(self.caught, self.documents)


@dataclass(frozen=True)
class Summary:
    documents: int
    errors: int
    field_accuracy: dict[str, Ratio]
    document_accuracy: Ratio
    kinds: dict[TamperKind, KindStats]
    clean_documents: int
    false_positive_documents: int
    false_positive_codes: int
    caught_read_errors: int
    silent_documents: int
    leaked_documents: int
    not_yet_detectable: dict[TamperKind, int]

    @property
    def leak(self) -> Ratio:
        return Ratio(self.leaked_documents, self.silent_documents)


def normalize_text(value: str) -> str:
    return " ".join(unicodedata.normalize("NFC", value).split())


def same(expected: object, actual: object) -> bool:
    if isinstance(expected, str) and isinstance(actual, str):
        return normalize_text(expected) == normalize_text(actual)
    return expected == actual  # Decimal so theo giá trị, date, None


def words_same_value(expected: str | None, actual: str | None) -> bool:
    """Tiền bằng chữ đúng khi hai bên đọc ra cùng một số ("mốt"/"một", "nghìn"/"ngàn" đều chấp nhận).

    Bên nào không parse được thì sai: không có giá trị để so thì không thể nói là đúng. Cả hai cùng
    trống thì đúng (phiếu không in tiền bằng chữ).
    """
    if expected is None and actual is None:
        return True
    if expected is None or actual is None:
        return False
    try:
        return parse_words(expected) == parse_words(actual)
    except AmountWordsParseError:
        return False


def _field_ok(name: str, truth: InvoiceExtraction, read: InvoiceExtraction) -> bool:
    if name == "amount_in_words":
        return words_same_value(truth.amount_in_words, read.amount_in_words)
    if name == "amount_in_words_literal":
        return same(truth.amount_in_words, read.amount_in_words)
    return same(getattr(truth, name), getattr(read, name))


def field_checks(truth: InvoiceExtraction, read: InvoiceExtraction | None) -> list[tuple[str, bool]]:
    """Danh sách (tên trường, đúng?) cho một tài liệu; `read=None` là extractor lỗi, mọi trường sai."""
    checks = [
        (name, read is not None and _field_ok(name, truth, read))
        for name in (*CRITICAL_FIELDS, *EXTRA_FIELDS)
    ]
    read_lines = read.line_items if read is not None else ()
    checks.append((LINE_COUNT, read is not None and len(read_lines) == len(truth.line_items)))
    for index in range(max(len(truth.line_items), len(read_lines))):
        for name in LINE_FIELDS:
            ok = (
                index < len(truth.line_items)
                and index < len(read_lines)
                and same(getattr(truth.line_items[index], name), getattr(read_lines[index], name))
            )
            checks.append((f"line_items.{name}", ok))
    return checks


def _critical_correct(checks: Iterable[tuple[str, bool]]) -> bool:
    return all(ok for name, ok in checks if name not in EXTRA_FIELDS)


def is_leaked(outcome: DocumentOutcome) -> bool:
    """Bộ kiểm tra im lặng trong khi trường trọng yếu sai hoặc tài liệu mang giả mạo bắt được."""
    if outcome.error is not None or outcome.findings or _only_undetectable(outcome):
        return False
    tampered = bool(DETECTABLE.intersection(outcome.document.spec.labels.kinds))
    return tampered or not _critical_correct(field_checks(outcome.document.truth, outcome.extraction))


def _only_undetectable(outcome: DocumentOutcome) -> bool:
    kinds = outcome.document.spec.labels.kinds
    return bool(kinds) and not DETECTABLE.intersection(kinds)


def summarize(outcomes: Sequence[DocumentOutcome]) -> Summary:
    fields: dict[str, list[int]] = {}
    documents_correct = 0
    kinds: dict[TamperKind, list[int]] = {}
    not_yet: Counter[TamperKind] = Counter()
    clean = fp_docs = fp_codes = caught_read = silent = leaked = 0

    for outcome in outcomes:
        checks = field_checks(outcome.document.truth, outcome.extraction)
        for name, ok in checks:
            hit_total = fields.setdefault(name, [0, 0])
            hit_total[0] += ok
            hit_total[1] += 1
        documents_correct += _critical_correct(checks)

        if outcome.error is not None:
            continue
        labels = outcome.document.spec.labels
        if _only_undetectable(outcome):
            not_yet.update(labels.kinds)
            continue
        codes = set(f.code for f in outcome.findings)
        silent += not codes
        leaked += is_leaked(outcome)
        detectable = [kind for kind in labels.kinds if kind in DETECTABLE]
        if detectable:
            expected = expected_codes(outcome.document.spec)
            unexpected = len(codes - expected)
            caught = bool(codes & expected)
            for kind in detectable:
                stats = kinds.setdefault(kind, [0, 0, 0])
                stats[0] += 1
                stats[1] += caught
                stats[2] += unexpected
        else:
            clean += 1
            if codes:
                if outcome.extraction == outcome.document.truth:
                    fp_docs += 1
                    fp_codes += len(codes)
                else:
                    caught_read += 1

    return Summary(
        documents=len(outcomes),
        errors=sum(o.error is not None for o in outcomes),
        field_accuracy={name: Ratio(h, t) for name, (h, t) in fields.items()},
        document_accuracy=Ratio(documents_correct, len(outcomes)),
        kinds={kind: KindStats(*kinds[kind]) for kind in TamperKind if kind in kinds},
        clean_documents=clean,
        false_positive_documents=fp_docs,
        false_positive_codes=fp_codes,
        caught_read_errors=caught_read,
        silent_documents=silent,
        leaked_documents=leaked,
        not_yet_detectable=dict(sorted(not_yet.items())),
    )


def summarize_by_profile(outcomes: Sequence[DocumentOutcome]) -> dict[str, Summary]:
    """`ALL` rồi từng hồ sơ chất lượng ảnh có mặt, theo thứ tự CLEAN, PHONE, POOR."""
    result = {ALL: summarize(outcomes)}
    for profile in QualityProfile:
        group = [o for o in outcomes if o.document.quality_profile is profile]
        if group:
            result[profile.value] = summarize(group)
    return result
