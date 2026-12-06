"""Tập hiệu chỉnh: khoảng 300 hóa đơn sinh theo seed (thiết kế OCR, mục 5.3).

- Phân bổ theo số lượng chính xác rồi xáo trộn bằng RNG của tập: 60/40 bệnh viện/garage, 50% sạch,
  phần giả mạo chia đều 7 loại, chất lượng ảnh 30/50/20. Tỷ lệ luôn đúng, không phụ thuộc may rủi.
- Mỗi hóa đơn có RNG riêng `Random(f"{seed}:{index}")`: seed dạng chuỗi là tất định, không phụ thuộc
  `PYTHONHASHSEED`. Không đọc giờ hệ thống.
- Sinh hóa đơn sạch trước, rồi áp đúng một phép giả mạo. Hóa đơn chỉ có một thuế suất.
"""

import random
from datetime import date, timedelta
from decimal import Decimal
from typing import Final

from evals.datagen import fixtures
from evals.datagen.fixtures import CatalogItem
from evals.datagen.invoices import line, with_totals
from evals.datagen.spec import InvoiceSpec, QualityProfile, Tampering, TamperKind, labels_for
from evals.datagen.tampering import TAMPERS
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType, LineItem, VatRate

DEFAULT_SEED: Final = 20261115
DEFAULT_COUNT: Final = 300
DEMO_TODAY: Final = date(2026, 11, 15)
CALIBRATION_KINDS: Final = (
    TamperKind.LINE_ARITHMETIC,
    TamperKind.LINE_SUM,
    TamperKind.VAT,
    TamperKind.TOTAL_OVERWRITE,
    TamperKind.AMOUNT_WORDS_DIGITS,
    TamperKind.DATE_OUT_OF_SERVICE,
    TamperKind.UNKNOWN_TAX_CODE,
)
"""`DUPLICATE_INVOICE_NO` cần lịch sử claim (dữ liệu của Module 2) nên chỉ có ở ca golden H3."""

_PROFILE_SHARES: Final = ((QualityProfile.CLEAN, 3), (QualityProfile.PHONE, 5), (QualityProfile.POOR, 2))


def _exact[T](shares: tuple[tuple[T, int], ...], count: int) -> list[T]:
    """Danh sách đúng `count` phần tử theo tỷ lệ; phần dư chia cho các mục đầu."""
    total = sum(weight for _, weight in shares)
    result: list[T] = []
    for value, weight in shares:
        result += [value] * (count * weight // total)
    index = 0
    while len(result) < count:
        result.append(shares[index % len(shares)][0])
        index += 1
    return result


def _plan(seed: int, count: int) -> list[tuple[InvoiceType, TamperKind | None, QualityProfile]]:
    rng = random.Random(f"calibration-plan:{seed}")
    tampered = count // 2
    kinds: list[TamperKind | None] = [CALIBRATION_KINDS[i % len(CALIBRATION_KINDS)] for i in range(tampered)]
    kinds += [None] * (count - tampered)
    rng.shuffle(kinds)
    profiles = _exact(_PROFILE_SHARES, count)
    rng.shuffle(profiles)
    # Giả mạo VAT cần hóa đơn có thuế (garage); số garage còn lại chia cho các hóa đơn khác.
    garages_left = count * 2 // 5 - kinds.count(TamperKind.VAT)
    others = [i for i, kind in enumerate(kinds) if kind is not TamperKind.VAT]
    garage_slots = set(rng.sample(others, garages_left))
    plan = []
    for index, kind in enumerate(kinds):
        is_garage = kind is TamperKind.VAT or index in garage_slots
        plan.append((InvoiceType.GARAGE if is_garage else InvoiceType.HOSPITAL, kind, profiles[index]))
    return plan


def generate(seed: int = DEFAULT_SEED, count: int = DEFAULT_COUNT) -> list[InvoiceSpec]:
    specs = []
    for index, (kind, tamper, profile) in enumerate(_plan(seed, count)):
        rng = random.Random(f"{seed}:{index}")
        doc_id = f"cal-{index:04d}"
        invoice = _clean_invoice(doc_id, kind, rng)
        tampering: tuple[Tampering, ...] = ()
        if tamper is not None:
            invoice, record = TAMPERS[tamper](invoice, rng)
            tampering = (record,)
        specs.append(InvoiceSpec(doc_id=doc_id, invoice=invoice, labels=labels_for(tampering, profile)))
    return specs


def _clean_invoice(doc_id: str, kind: InvoiceType, rng: random.Random) -> InvoiceExtraction:
    seller = rng.choice([s for s in fixtures.load_sellers() if s.kind is kind])
    start = DEMO_TODAY - timedelta(days=rng.randint(5, 150))
    if kind is InvoiceType.HOSPITAL:
        days = rng.choice((0, 0, 1, 2, 3, 5, 7))
        diagnosis = rng.choice(fixtures.DIAGNOSES_INPATIENT if days else fixtures.DIAGNOSES_OUTPATIENT)
        lines = _hospital_lines(days, rng)
        plate = None
    else:
        days = rng.randint(1, 6)
        diagnosis = rng.choice(fixtures.DAMAGES)
        lines = _garage_lines(rng)
        plate = fixtures.plate_number(rng)
    end = start + timedelta(days=days)
    issued = end + timedelta(days=rng.choice((0, 0, 0, 1, 2)))
    invoice = InvoiceExtraction(
        invoice_type=kind,
        invoice_symbol=f"{rng.choice('12')}C{issued.year % 100:02d}T{seller.symbol_suffix}",
        invoice_no=fixtures.invoice_no(rng),
        issue_date=issued,
        lookup_code=fixtures.lookup_code(seller, issued.year, rng),
        tax_authority_code=fixtures.tax_authority_code(doc_id),
        seller_name=seller.name,
        seller_tax_code=seller.tax_code,
        seller_address=seller.address,
        buyer_name=fixtures.person_name(rng),
        buyer_citizen_id=fixtures.citizen_id(rng),
        service_start=start,
        service_end=end,
        diagnosis_or_damage=diagnosis,
        plate_number=plate,
        line_items=lines,
        currency="VND",
    )
    return with_totals(invoice)


def _price(item: CatalogItem, rng: random.Random) -> Decimal:
    """Đơn giá dao động 80-130% giá tham chiếu, làm tròn tới nghìn đồng (thấp nhất 1.000)."""
    raw = item.reference_price * Decimal(rng.randint(80, 130)) / 100
    return max(Decimal(1000), (raw / 1000).to_integral_value() * 1000)


def _hospital_lines(days: int, rng: random.Random) -> tuple[LineItem, ...]:
    items = fixtures.catalog(InvoiceType.HOSPITAL)
    pool = [item for item in items if days or not item.inpatient_only]
    chosen = rng.sample(pool, rng.randint(2, min(5, len(pool))))
    if days and not any(item.item_code == "MED-ROOM-STD" for item in chosen):
        chosen.insert(0, next(item for item in items if item.item_code == "MED-ROOM-STD"))
    lines = []
    for item in chosen:
        if item.item_code == "MED-ROOM-STD":
            quantity = max(days, 1)
        elif item.unit in ("viên", "lọ", "chai"):
            quantity = rng.randint(2, 20)
        else:
            quantity = 1
        lines.append(_line(item, quantity, rng, VatRate.KCT))
    return tuple(lines)


def _garage_lines(rng: random.Random) -> tuple[LineItem, ...]:
    items = fixtures.catalog(InvoiceType.GARAGE)
    chosen = rng.sample(list(items), rng.randint(1, 4))
    lines = [_line(item, rng.randint(1, 3) if item.unit == "tấm" else 1, rng, VatRate.TEN) for item in chosen]
    lines.append(_line(fixtures.labor_item(), rng.randint(1, 8), rng, VatRate.TEN))
    return tuple(lines)


def _line(item: CatalogItem, quantity: int, rng: random.Random, rate: VatRate) -> LineItem:
    return line(item.description, quantity, _price(item, rng), rate, unit=item.unit, item_code=item.item_code)
