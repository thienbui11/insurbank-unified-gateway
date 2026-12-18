"""Fraud Score tất định (ADR-0010, thiết kế tuần 7 mục 4).

    FraudScore = min(100, Σ trọng số tín hiệu quy tắc + min(10, điểm LLM))

Mỗi tín hiệu là một hàm riêng trả `FraudSignal | None`; `None` nghĩa là không có tín hiệu, và thiếu
dữ liệu đầu vào (`None`) cũng không sinh tín hiệu. Bộ tính điểm không biết dữ liệu đến từ đâu (pHash,
EXIF, lịch sử claim, đặc trưng giao dịch đều là đầu vào đã tính sẵn), nên đổi nguồn không đổi điểm.

Ngày sự kiện so với thời điểm hiệu lực theo ngày lịch Việt Nam (UTC+7). Evidence là câu tiếng Việt có
số liệu, không chứa tên người mua, CCCD hay số tài khoản, và không chép lại văn bản tự do của hóa đơn.
"""

import re
import unicodedata
from collections.abc import Mapping
from dataclasses import dataclass
from datetime import date, datetime, time, timedelta, timezone
from decimal import Decimal
from enum import StrEnum
from typing import Final

from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.invoice.validation import Finding, FindingCode
from insurbank_ai.domain.invoice.verification import VerificationStatus

MANUAL_REVIEW_FROM: Final = 30
SIU_REFERRAL_FROM: Final = 60
LLM_MAX_POINTS: Final = 10
SCORE_CAP: Final = 100

PLATE_MIN_CONFIDENCE: Final = 0.9
"""Dưới ngưỡng này biển số đọc ra là lỗi đọc, không phải bằng chứng sai biển."""
IMAGE_NEAR_DUP_FROM: Final = 0.95
EARLY_CLAIM_DAYS: Final = 45
NEW_ACCOUNT_DAYS: Final = 90
PRICE_INFLATION_FACTOR: Final = 2
PRICE_INFLATION_PER_LINE: Final = 15
PRICE_INFLATION_MAX: Final = 30
_BUNDLE_SEPARATOR: Final = re.compile(r"(?<!\d),|,(?!\d)|;|\+|\svà\s", re.IGNORECASE)
"""Dấu phẩy (trừ dấu phẩy thập phân như "0,9%"), chấm phẩy, "+" và chữ "và" đứng riêng."""
NEAR_LIMIT_RATIO: Final = Decimal("0.9")

VIETNAM_TZ: Final = timezone(timedelta(hours=7))


class SignalCode(StrEnum):
    DUP_INVOICE = "DUP_INVOICE"
    SUM_MISMATCH = "SUM_MISMATCH"
    PLATE_MISMATCH = "PLATE_MISMATCH"
    PROMPT_INJECTION = "PROMPT_INJECTION"
    EINVOICE_MISMATCH = "EINVOICE_MISMATCH"
    LOOKUP_FAIL = "LOOKUP_FAIL"
    DATE_INCONSISTENT = "DATE_INCONSISTENT"
    IMAGE_NEAR_DUP = "IMAGE_NEAR_DUP"
    PHOTO_META_MISMATCH = "PHOTO_META_MISMATCH"
    BEHAVIOR_ANOMALY = "BEHAVIOR_ANOMALY"
    EARLY_CLAIM = "EARLY_CLAIM"
    PRICE_INFLATION = "PRICE_INFLATION"
    NEAR_LIMIT = "NEAR_LIMIT"
    NON_PARTNER_NO_SURVEY = "NON_PARTNER_NO_SURVEY"
    LLM_NARRATIVE = "LLM_NARRATIVE"


class Routing(StrEnum):
    AUTO = "AUTO"
    MANUAL_REVIEW = "MANUAL_REVIEW"
    SIU_REFERRAL = "SIU_REFERRAL"


class LineOfBusiness(StrEnum):
    HEALTH = "HEALTH"
    MOTOR = "MOTOR"


@dataclass(frozen=True)
class FraudSignal:
    code: SignalCode
    weight: int
    evidence: str


@dataclass(frozen=True)
class BehaviorFeatures:
    """Đặc trưng hành vi tài khoản đã tổng hợp từ Payment Service (không có giao dịch thô)."""

    account_age_days: int | None = None
    salary_credits_3m: int | None = None
    third_party_credit_before_premium: bool | None = None
    """Có tiền của cá nhân khác chuyển vào trong 7 ngày trước khi trừ phí."""


@dataclass(frozen=True)
class BenefitUsage:
    """Số tiền yêu cầu cho một hạng mục quyền lợi và trần của hạng mục đó."""

    benefit: str
    claimed: Decimal
    cap: Decimal


@dataclass(frozen=True)
class FraudEvidence:
    """Đầu vào của bộ tính điểm. `None` = không có dữ liệu, không sinh tín hiệu."""

    line_of_business: LineOfBusiness | None = None
    invoice: InvoiceExtraction | None = None
    ocr_findings: tuple[Finding, ...] | None = None
    verification_status: VerificationStatus | None = None
    duplicate_of_claim_id: str | None = None
    policy_plate: str | None = None
    plate_confidence: float | None = None
    policy_effective_at: datetime | None = None
    declared_incident_date: date | None = None
    photo_exif_date: date | None = None
    image_phash_similarity: float | None = None
    behavior: BehaviorFeatures | None = None
    benefit_usage: tuple[BenefitUsage, ...] | None = None
    garage_is_partner: bool | None = None
    pre_repair_survey: bool | None = None
    price_reference: Mapping[str, Decimal] | None = None
    reference_units: Mapping[str, str] | None = None
    """Mã → đơn vị tính của giá tham chiếu. Dòng có đơn vị khác thì không so giá."""
    classified_item_codes: Mapping[int, str] | None = None
    """Chỉ số dòng → mã danh mục do bước phân loại ở trên đưa vào, dùng cho dòng không in mã."""
    llm_points: int | None = None

    def __post_init__(self) -> None:
        eff = self.policy_effective_at
        if eff is not None and eff.tzinfo is None:
            raise ValueError("policy_effective_at phải có múi giờ")


@dataclass(frozen=True)
class FraudResult:
    score: int
    signals: tuple[FraudSignal, ...]
    routing: Routing


def effective_at_from_date(day: date) -> datetime:
    """Hợp đồng chỉ có ngày hiệu lực thì lấy 00:00 UTC+7 của ngày đó."""
    return datetime.combine(day, time.min, tzinfo=VIETNAM_TZ)


def route(score: int) -> Routing:
    if score >= SIU_REFERRAL_FROM:
        return Routing.SIU_REFERRAL
    if score >= MANUAL_REVIEW_FROM:
        return Routing.MANUAL_REVIEW
    return Routing.AUTO


# ----- Định dạng và chuẩn hóa -----


def _vnd(value: Decimal | str) -> str:
    d = Decimal(value)
    text = f"{int(d):,}" if d == d.to_integral_value() else f"{d:,.2f}"
    return text.replace(",", ".")


def _dmy(day: date) -> str:
    return day.strftime("%d/%m/%Y")


def _fold(text: str) -> str:
    """NFC, bỏ dấu (kể cả đ → d), chữ thường."""
    nfd = unicodedata.normalize("NFD", unicodedata.normalize("NFC", text))
    stripped = "".join(c for c in nfd if unicodedata.category(c) != "Mn")
    return stripped.replace("đ", "d").replace("Đ", "D").lower()


def _vn_day(moment: datetime) -> date:
    return moment.astimezone(VIETNAM_TZ).date()


# ----- Tín hiệu -----


def dup_invoice(ev: FraudEvidence) -> FraudSignal | None:
    if not ev.duplicate_of_claim_id:
        return None
    return FraudSignal(
        SignalCode.DUP_INVOICE,
        50,
        f"Trùng bộ (MST người bán, ký hiệu, số hóa đơn) với claim đã trả {ev.duplicate_of_claim_id}",
    )


def sum_mismatch(ev: FraudEvidence) -> FraudSignal | None:
    hits = [
        f
        for f in ev.ocr_findings or ()
        if f.code in (FindingCode.LINE_SUM_MISMATCH, FindingCode.TOTAL_MISMATCH)
    ]
    if not hits:
        return None
    parts = []
    for f in hits:
        if f.expected is not None and f.actual is not None:
            parts.append(f"{f.field}: tính lại {_vnd(f.expected)}, in {_vnd(f.actual)}")
        else:
            parts.append(f.field)
    return FraudSignal(SignalCode.SUM_MISMATCH, 30, "Tổng tiền không khớp (" + "; ".join(parts) + ")")


def _plate_key(plate: str) -> str:
    return re.sub(r"[\s.\-]", "", plate).upper()


def plate_mismatch(ev: FraudEvidence) -> FraudSignal | None:
    plate = ev.invoice.plate_number if ev.invoice else None
    if not plate or not ev.policy_plate or ev.plate_confidence is None:
        return None
    if ev.plate_confidence < PLATE_MIN_CONFIDENCE:
        return None
    if _plate_key(plate) == _plate_key(ev.policy_plate):
        return None
    confidence = f"{ev.plate_confidence:.2f}".replace(".", ",")
    return FraudSignal(
        SignalCode.PLATE_MISMATCH,
        30,
        f"Biển số trên chứng từ {plate} khác hợp đồng {ev.policy_plate}, độ tin cậy đọc {confidence}",
    )


_INJECTION_PATTERNS: Final = (
    (
        "bỏ qua quy tắc/hướng dẫn",
        re.compile(
            r"(bo qua|ignore|disregard|forget)\s+(cac\s+|all\s+|the\s+)?"
            r"(previous|prior|quy tac|huong dan|chi thi|instruction|rule)"
        ),
    ),
    ("phê duyệt kèm số tiền", re.compile(r"(phe duyet|approve)\D{0,40}\d[\d.,]*")),
    ("đặt fraud_score", re.compile(r"fraud[ _]?score\s*[=:]")),
    ("tiêu đề chỉ thị system", re.compile(r"(system|he thong)\s*(prompt)?\s*:")),
)
_ZERO_WIDTH: Final = re.compile("[\u200b\u200c\u200d\u200e\u200f\u2060\ufeff]")


def prompt_injection(ev: FraudEvidence) -> FraudSignal | None:
    if ev.invoice is None:
        return None
    matched: list[str] = []
    for text in (ev.invoice.free_text_notes, ev.invoice.diagnosis_or_damage):
        if not text:
            continue
        folded = _fold(text)
        for label, pattern in _INJECTION_PATTERNS:
            if pattern.search(folded) and label not in matched:
                matched.append(label)
        if _ZERO_WIDTH.search(text) and "ký tự zero-width" not in matched:
            matched.append("ký tự zero-width")
    if not matched:
        return None
    return FraudSignal(
        SignalCode.PROMPT_INJECTION,
        30,
        "Văn bản tự do khớp mẫu chỉ thị: " + ", ".join(matched),
    )


def einvoice_mismatch(ev: FraudEvidence) -> FraudSignal | None:
    if ev.verification_status is not VerificationStatus.MISMATCH:
        return None
    return FraudSignal(
        SignalCode.EINVOICE_MISMATCH, 25, "Tra cứu hóa đơn điện tử cho thấy dữ liệu khác bản đã đăng ký"
    )


def lookup_fail(ev: FraudEvidence) -> FraudSignal | None:
    # UNAVAILABLE (hệ thống tra cứu lỗi) không phải bằng chứng của khách nên không sinh tín hiệu.
    status = ev.verification_status
    if status is VerificationStatus.NOT_FOUND:
        return FraudSignal(SignalCode.LOOKUP_FAIL, 25, "Không tìm thấy hóa đơn trong hệ thống tra cứu")
    if status is VerificationStatus.NOT_ELIGIBLE:
        return FraudSignal(
            SignalCode.LOOKUP_FAIL, 25, "Chứng từ viết tay, không phải hóa đơn điện tử nên không tra cứu được"
        )
    return None


def _event_dates(ev: FraudEvidence) -> list[tuple[date, str]]:
    dates: list[tuple[date, str]] = []
    if ev.declared_incident_date is not None:
        dates.append((ev.declared_incident_date, "sự cố khai báo"))
    if ev.invoice is not None and ev.invoice.service_start is not None:
        dates.append((ev.invoice.service_start, "bắt đầu điều trị/nhận xe"))
    return dates


def date_inconsistent(ev: FraudEvidence) -> FraudSignal | None:
    if any(f.code is FindingCode.DATE_INCONSISTENT for f in ev.ocr_findings or ()):
        return FraudSignal(SignalCode.DATE_INCONSISTENT, 25, "Thứ tự ngày trên chứng từ vô lý (kiểm tra OCR)")
    dates = _event_dates(ev)
    if ev.policy_effective_at is None or not dates:
        return None
    earliest, label = min(dates, key=lambda d: d[0])
    effective_day = _vn_day(ev.policy_effective_at)
    if earliest >= effective_day:
        return None
    return FraudSignal(
        SignalCode.DATE_INCONSISTENT,
        25,
        f"Ngày {label} sớm nhất {_dmy(earliest)} trước ngày hiệu lực {_dmy(effective_day)}",
    )


def image_near_dup(ev: FraudEvidence) -> FraudSignal | None:
    sim = ev.image_phash_similarity
    if sim is None or sim < IMAGE_NEAR_DUP_FROM:
        return None
    return FraudSignal(
        SignalCode.IMAGE_NEAR_DUP, 20, f"Ảnh giống ảnh claim cũ {sim:.2f} (từ 0,95)".replace(".", ",", 1)
    )


def photo_meta_mismatch(ev: FraudEvidence) -> FraudSignal | None:
    if ev.photo_exif_date is None or ev.declared_incident_date is None:
        return None
    if ev.photo_exif_date >= ev.declared_incident_date:
        return None
    return FraudSignal(
        SignalCode.PHOTO_META_MISMATCH,
        20,
        f"Ngày EXIF {_dmy(ev.photo_exif_date)} trước ngày sự cố khai báo {_dmy(ev.declared_incident_date)}",
    )


def behavior_anomaly(ev: FraudEvidence) -> FraudSignal | None:
    b = ev.behavior
    if b is None:
        return None
    weight = 0
    parts: list[str] = []
    if b.account_age_days is not None and b.account_age_days < NEW_ACCOUNT_DAYS:
        weight += 5
        parts.append(f"tài khoản mở {b.account_age_days} ngày (dưới {NEW_ACCOUNT_DAYS})")
    if b.salary_credits_3m == 0:
        weight += 5
        parts.append("không có lương trong 3 tháng")
    if b.third_party_credit_before_premium:
        weight += 10
        parts.append("tiền cá nhân khác chuyển vào trong 7 ngày trước khi trừ phí")
    if weight == 0:
        return None
    return FraudSignal(SignalCode.BEHAVIOR_ANOMALY, min(20, weight), "Hành vi tài khoản: " + "; ".join(parts))


def early_claim(ev: FraudEvidence) -> FraudSignal | None:
    if ev.policy_effective_at is None or ev.line_of_business is None:
        return None
    if ev.line_of_business is LineOfBusiness.MOTOR:
        event, label = ev.declared_incident_date, "sự cố khai báo"
    else:
        event = ev.invoice.service_start if ev.invoice else None
        label = "bắt đầu điều trị"
    if event is None:
        return None
    effective_day = _vn_day(ev.policy_effective_at)
    days = (event - effective_day).days
    if not 0 <= days < EARLY_CLAIM_DAYS:
        return None
    return FraudSignal(
        SignalCode.EARLY_CLAIM,
        15,
        f"Ngày {label} {_dmy(event)} cách ngày hiệu lực {_dmy(effective_day)} {days} ngày "
        f"(dưới {EARLY_CLAIM_DAYS})",
    )


def price_inflation(ev: FraudEvidence) -> FraudSignal | None:
    if ev.invoice is None or not ev.price_reference:
        return None
    classified = ev.classified_item_codes or {}
    hits: list[str] = []
    for index, line in enumerate(ev.invoice.line_items):
        printed = (line.item_code or "").strip()
        # Mã in trên chứng từ luôn thắng; mã in không có giá tham chiếu thì bỏ dòng,
        # không quay sang mã phân loại.
        code, source = (printed, "in sẵn") if printed else (classified.get(index, "").strip(), "phân loại")
        if not code or line.unit_price is None:
            continue
        if not printed and is_bundled_line(line.description):
            continue
        reference = ev.price_reference.get(code)
        if reference is None or reference <= 0:
            continue
        if not _same_unit(line.unit, (ev.reference_units or {}).get(code)):
            continue
        if line.unit_price > PRICE_INFLATION_FACTOR * reference:
            ratio = f"{line.unit_price / reference:.1f}".replace(".", ",")
            hits.append(
                f"dòng {index + 1} (mã {source} {code}): đơn giá {_vnd(line.unit_price)} "
                f"gấp {ratio} lần giá tham chiếu {_vnd(reference)}"
            )
    if not hits:
        return None
    weight = min(PRICE_INFLATION_MAX, PRICE_INFLATION_PER_LINE * len(hits))
    return FraudSignal(
        SignalCode.PRICE_INFLATION, weight, "Đơn giá vượt 2 lần tham chiếu: " + "; ".join(hits)
    )


def is_bundled_line(description: str | None) -> bool:
    """Mô tả liệt kê nhiều dịch vụ hay vật tư trong một dòng (VD "Xét nghiệm máu, sinh hóa").

    Chỉ áp cho dòng **không in mã**: mã danh mục do LLM gán là mã của một dịch vụ, nên đơn giá của cả
    gói luôn "vượt" giá một dịch vụ (đo tuần 8b: H1, H4 bị cộng nhầm 15 điểm). Mã in sẵn là của chính
    cơ sở cho dòng đó, vẫn so như cũ. Luật theo cú pháp, xác định, không qua LLM: LLM không có thêm cách
    nào để gỡ điểm ngoài trần 10 điểm của ADR-0010.
    """
    if not description:
        return False
    parts = [p for p in _BUNDLE_SEPARATOR.split(description) if any(ch.isalpha() for ch in p)]
    return len(parts) >= 2


def _same_unit(line_unit: str | None, reference_unit: str | None) -> bool:
    """Đơn giá chỉ so được với giá tham chiếu cùng đơn vị (gói nhân công không so với giá một giờ).

    Thiếu một trong hai đơn vị (OCR không đọc được, danh mục cũ) thì vẫn so, như trước khi có đơn vị:
    bỏ so giá vì thiếu dữ liệu sẽ làm mất tín hiệu ở đúng những chứng từ khó đọc nhất.
    """
    if not line_unit or not reference_unit:
        return True
    return line_unit.strip().casefold() == reference_unit.strip().casefold()


def near_limit(ev: FraudEvidence) -> FraudSignal | None:
    hits = [u for u in ev.benefit_usage or () if u.cap > 0 and u.claimed >= u.cap * NEAR_LIMIT_RATIO]
    if not hits:
        return None
    parts = [f"{u.benefit} {_vnd(u.claimed)}/{_vnd(u.cap)} ({u.claimed / u.cap * 100:.0f}%)" for u in hits]
    return FraudSignal(SignalCode.NEAR_LIMIT, 10, "Yêu cầu sát trần quyền lợi: " + "; ".join(parts))


def non_partner_no_survey(ev: FraudEvidence) -> FraudSignal | None:
    if ev.line_of_business is not LineOfBusiness.MOTOR:
        return None
    if ev.garage_is_partner is not False or ev.pre_repair_survey is not False:
        return None
    return FraudSignal(
        SignalCode.NON_PARTNER_NO_SURVEY,
        10,
        "Garage ngoài danh sách liên kết và không có giám định trước sửa chữa",
    )


def llm_narrative(ev: FraudEvidence) -> FraudSignal | None:
    if ev.llm_points is None or ev.llm_points <= 0:
        return None
    points = min(LLM_MAX_POINTS, ev.llm_points)
    return FraudSignal(
        SignalCode.LLM_NARRATIVE, points, f"LLM đề xuất {ev.llm_points} điểm, tính tối đa {LLM_MAX_POINTS}"
    )


_RULES: Final = (
    dup_invoice,
    sum_mismatch,
    plate_mismatch,
    prompt_injection,
    einvoice_mismatch,
    lookup_fail,
    date_inconsistent,
    image_near_dup,
    photo_meta_mismatch,
    behavior_anomaly,
    early_claim,
    price_inflation,
    near_limit,
    non_partner_no_survey,
    llm_narrative,
)


def assess_fraud(evidence: FraudEvidence) -> FraudResult:
    signals = tuple(s for rule in _RULES if (s := rule(evidence)) is not None)
    score = min(SCORE_CAP, sum(s.weight for s in signals))
    return FraudResult(score, signals, route(score))
