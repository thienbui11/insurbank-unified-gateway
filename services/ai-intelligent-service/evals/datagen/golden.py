"""Mười hai đặc tả hóa đơn golden (thiết kế OCR, mục 5.2).

Script này là "nguồn"; `mock-data/claims/invoices/<CASE>.json` là đáp án được review và commit.
Chạy lại sau khi sửa script:

    uv run python -m evals.datagen.golden

Ràng buộc từng ca lấy từ `golden_cases.json`, `docs/claim-mock-data.md` và `seed/policy_seed.sql`
(ngày hiệu lực hợp đồng, tên khách hàng). Một test kiểm tra file đã commit khớp với script.
"""

import random
from dataclasses import replace
from datetime import date
from decimal import Decimal
from pathlib import Path
from typing import Final

from evals.datagen import fixtures
from evals.datagen.fixtures import MOCK_DATA, Seller, seller_by_tax_code
from evals.datagen.invoices import line, subtotal_for_total, with_totals
from evals.datagen.spec import (
    InvoiceSpec,
    QualityProfile,
    Tampering,
    TamperKind,
    dump_spec,
    labels_for,
)
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction, InvoiceType, LineItem, VatRate
from insurbank_ai.domain.invoice.vi_money_words import to_words

INVOICES_DIR: Final = MOCK_DATA / "claims" / "invoices"
CASE_ORDER: Final = ("H1", "H2", "H3", "H4", "H5", "M1", "M2", "M3", "M4", "E1", "E2", "E3")
# Bộ ảnh cho kịch bản demo web; E2B là hóa đơn thứ hai của khách E2, không thuộc 12 ca chấm điểm.
DEMO_ORDER: Final = ("H1", "H4", "H5", "M4", "E3", "E2", "E2B")
KCT: Final = VatRate.KCT
TEN: Final = VatRate.TEN


def _rng(case_id: str) -> random.Random:
    return random.Random(f"golden:{case_id}")


def _hospital(
    case_id: str,
    seller_tax_code: str,
    *,
    buyer: str | None,
    service: tuple[date, date],
    issued: date,
    diagnosis: str,
    lines: tuple[LineItem, ...],
    invoice_no: str | None = None,
    lookup: str | None = None,
) -> InvoiceExtraction:
    return with_totals(
        _e_invoice(
            case_id,
            InvoiceType.HOSPITAL,
            seller_by_tax_code(seller_tax_code),
            buyer,
            service,
            issued,
            diagnosis,
            lines,
            invoice_no,
            lookup,
        )
    )


def _garage(
    case_id: str,
    seller_tax_code: str,
    *,
    total: int,
    plate: str,
    service: tuple[date, date],
    issued: date,
    damage: str,
    parts: tuple[LineItem, ...],
) -> InvoiceExtraction:
    """Hóa đơn garage thuế 10% có tổng cố định: dòng nhân công trọn gói bù cho khớp tiền hàng."""
    subtotal = subtotal_for_total(Decimal(total), TEN)
    parts_sum = sum((item.amount or Decimal(0) for item in parts), Decimal(0))
    # Không gắn mã AUTO-LABOR-HR: giá tham chiếu tính theo giờ, gói trọn sẽ bị coi là thổi giá.
    labor = line("Nhân công tháo lắp, căn chỉnh", 1, subtotal - parts_sum, TEN, unit="gói")
    seller = seller_by_tax_code(seller_tax_code)
    invoice = _e_invoice(case_id, InvoiceType.GARAGE, seller, None, service, issued, damage, (*parts, labor))
    return with_totals(replace(invoice, plate_number=plate))


def _e_invoice(
    case_id: str,
    kind: InvoiceType,
    seller: Seller,
    buyer: str | None,
    service: tuple[date, date],
    issued: date,
    diagnosis: str,
    lines: tuple[LineItem, ...],
    invoice_no: str | None = None,
    lookup: str | None = None,
) -> InvoiceExtraction:
    rng = _rng(case_id)
    year = issued.year % 100
    return InvoiceExtraction(
        invoice_type=kind,
        invoice_symbol=f"1C{year:02d}T{seller.symbol_suffix}",
        invoice_no=invoice_no or fixtures.invoice_no(rng),
        issue_date=issued,
        lookup_code=lookup or fixtures.lookup_code(seller, issued.year, rng),
        tax_authority_code=fixtures.tax_authority_code(f"golden-{case_id}"),
        seller_name=seller.name,
        seller_tax_code=seller.tax_code,
        seller_address=seller.address,
        buyer_name=buyer or fixtures.person_name(rng),
        buyer_citizen_id=fixtures.citizen_id(rng),
        service_start=service[0],
        service_end=service[1],
        diagnosis_or_damage=diagnosis,
        line_items=lines,
        currency="VND",
    )


def _med(code: str | None, text: str, unit: str, quantity: int, price: int) -> LineItem:
    return line(text, quantity, price, KCT, unit=unit, item_code=code)


def _part(code: str, text: str, quantity: int, price: int) -> LineItem:
    return line(text, quantity, price, TEN, unit="cái", item_code=code)


def _spec(
    case_id: str,
    invoice: InvoiceExtraction,
    profile: QualityProfile,
    tampering: tuple[Tampering, ...] = (),
    overrides: dict[str, float] | None = None,
) -> InvoiceSpec:
    return InvoiceSpec(
        doc_id=f"golden-{case_id}",
        invoice=invoice,
        labels=labels_for(tampering, profile, case_id=case_id, degrade_overrides=overrides),
    )


def build_golden_specs() -> list[InvoiceSpec]:
    specs = [
        _spec("H1", _h1(), QualityProfile.CLEAN),
        _spec("H2", _h2(), QualityProfile.PHONE),
        _spec(
            "H3",
            _h3(),
            QualityProfile.PHONE,
            (Tampering(TamperKind.DUPLICATE_INVOICE_NO, {"previous_claim_id": "CLM-2026-0412"}),),
        ),
        _h4(),
        _spec("H5", _h5(), QualityProfile.CLEAN),
        _spec("M1", _m1(), QualityProfile.PHONE),
        _spec("M2", _m2(), QualityProfile.PHONE),
        _spec("M3", _m3(), QualityProfile.PHONE),
        _spec("M4", _m4(), QualityProfile.CLEAN),
        # E1: tổng in 8.450.000; ảnh mờ, xoay 7° để chữ số 8 dễ đọc nhầm thành 6.
        _spec("E1", _e1(), QualityProfile.POOR, overrides={"rotate_deg": 7.0}),
        _spec("E2", _e2(), QualityProfile.CLEAN),
        _spec("E3", _e3(), QualityProfile.CLEAN),
    ]
    if [s.labels.case_id for s in specs] != list(CASE_ORDER):
        raise RuntimeError("Thứ tự ca golden lệch CASE_ORDER")
    return specs


def build_demo_specs() -> list[InvoiceSpec]:
    specs = {spec.labels.case_id: spec for spec in build_golden_specs()}
    specs["E2B"] = _spec("E2B", _e2b(), QualityProfile.CLEAN)
    return [specs[case_id] for case_id in DEMO_ORDER]


def _h1() -> InvoiceExtraction:
    return _hospital(
        "H1",
        "0319876543",
        buyer="Nguyễn Minh Anh",
        service=(date(2026, 10, 2), date(2026, 10, 5)),
        issued=date(2026, 10, 5),
        diagnosis="K35.8 Viêm ruột thừa cấp",
        invoice_no="00012873",
        lookup="AP2026-7KQ9X1",
        lines=(
            _med("MED-ROOM-STD", "Giường bệnh thường", "ngày", 3, 1_500_000),
            _med("MED-APPX-LAP", "Phẫu thuật nội soi cắt ruột thừa", "lần", 1, 13_500_000),
            _med("MED-CT-ABD", "Chụp CT ổ bụng có cản quang", "lần", 1, 2_400_000),
            _med("MED-CEF-1G", "Ceftriaxone 1g", "lọ", 6, 48_000),
            _med(None, "Xét nghiệm máu, sinh hóa", "lần", 1, 1_150_000),
        ),
    )


def _h2() -> InvoiceExtraction:
    return _hospital(
        "H2",
        "0319000211",
        buyer=None,
        service=(date(2026, 11, 3), date(2026, 11, 3)),
        issued=date(2026, 11, 3),
        diagnosis="J02.9 Viêm họng cấp",
        lines=(
            _med("MED-EXAM-OUT", "Khám bệnh", "lần", 1, 150_000),
            _med("MED-BLOOD", "Xét nghiệm công thức máu", "lần", 1, 180_000),
            _med("MED-PARA", "Paracetamol 500mg", "viên", 20, 2_000),
            _med(None, "Amoxicillin 500mg", "viên", 20, 36_500),
            _med(None, "Thực phẩm chức năng tăng sức đề kháng", "hộp", 1, 850_000),
        ),
    )


def _h3() -> InvoiceExtraction:
    # Hóa đơn đã được trả ở claim CLM-2026-0412 (tháng 4), nay nộp lại.
    return _hospital(
        "H3",
        "0319000233",
        buyer=None,
        service=(date(2026, 4, 10), date(2026, 4, 10)),
        issued=date(2026, 4, 10),
        diagnosis="K29.7 Viêm dạ dày",
        lines=(
            _med("MED-EXAM-OUT", "Khám bệnh", "lần", 1, 150_000),
            _med("MED-ULTRA", "Siêu âm ổ bụng", "lần", 1, 250_000),
            _med("MED-BLOOD", "Xét nghiệm công thức máu", "lần", 1, 180_000),
            _med(None, "Omeprazole 20mg", "viên", 28, 27_500),
        ),
    )


def _h4() -> InvoiceSpec:
    clean = _hospital(
        "H4",
        "0318765432",
        buyer="Lê Thị Hoa",
        service=(date(2026, 10, 11), date(2026, 10, 16)),
        issued=date(2026, 10, 16),
        diagnosis="A97.0 Sốt xuất huyết Dengue",
        invoice_no="00004519",
        lookup="BT2026-M2P8A4",
        lines=(
            _med("MED-ROOM-STD", "Giường bệnh thường", "ngày", 5, 1_500_000),
            _med(None, "Xét nghiệm NS1, công thức máu", "lần", 1, 2_100_000),
            _med("MED-CEF-1G", "Ceftriaxone 1g", "lọ", 10, 145_000),
            _med(None, "Dịch truyền", "lần", 1, 1_200_000),
        ),
    )
    # Chỉ chữ số "1" của tổng bị tô thành "4" (docs/claim-mock-data.md): 12.250.000 → 42.250.000.
    # Tiền hàng, thuế và tiền bằng chữ giữ nguyên.
    tampered = replace(clean, total_amount=Decimal(42_250_000))
    tampering = Tampering(TamperKind.TOTAL_OVERWRITE, {"total_amount": str(int(clean.total_amount or 0))})
    return _spec("H4", tampered, QualityProfile.PHONE, (tampering,))


def _h5() -> InvoiceExtraction:
    # Hợp đồng SK-2026-000951 hiệu lực 20/09/2026; phẫu thuật ngày thứ 34 (24/10), sát trần 50 triệu.
    return _hospital(
        "H5",
        "0319000251",
        buyer="Trần Văn Bình",
        service=(date(2026, 10, 24), date(2026, 10, 26)),
        issued=date(2026, 10, 26),
        diagnosis="M51.1 Thoát vị đĩa đệm cột sống thắt lưng có bệnh lý rễ thần kinh",
        lines=(
            _med("MED-DISC-SURG", "Phẫu thuật thoát vị đĩa đệm cột sống thắt lưng", "lần", 1, 48_000_000),
            _med("MED-MRI", "Chụp cộng hưởng từ (MRI) cột sống", "lần", 1, 2_800_000),
            _med("MED-ROOM-STD", "Giường bệnh thường", "ngày", 2, 1_500_000),
            _med("MED-IV", "Dịch truyền Natri clorid 0,9%", "chai", 10, 120_000),
            _med("MED-BLOOD", "Xét nghiệm công thức máu", "lần", 1, 200_000),
        ),
    )


def _m1() -> InvoiceExtraction:
    return _garage(
        "M1",
        "0318000251",
        total=16_300_000,
        plate="51K-234.56",
        service=(date(2026, 11, 4), date(2026, 11, 7)),
        issued=date(2026, 11, 7),
        damage="Va chạm phía trước",
        parts=(
            _part("AUTO-HEAD-VIOS", "Đèn pha trái Toyota Vios", 1, 6_800_000),
            _part("AUTO-BUMP-VIOS", "Cản trước Toyota Vios", 1, 4_200_000),
            line("Sơn tấm thân xe", 2, 1_500_000, TEN, unit="tấm", item_code="AUTO-PAINT-PANEL"),
        ),
    )


def _m2() -> InvoiceExtraction:
    # Garage nhận xe 31/10, trước ngày mua bảo hiểm 01/11 (ngày mua không in trên hóa đơn).
    return _garage(
        "M2",
        "0318000262",
        total=22_400_000,
        plate="51H-468.21",
        service=(date(2026, 10, 31), date(2026, 11, 5)),
        issued=date(2026, 11, 5),
        damage="Va chạm phía trước",
        parts=(
            _part("AUTO-HEAD-VIOS", "Đèn pha trái Toyota Vios", 1, 6_800_000),
            _part("AUTO-BUMP-VIOS", "Cản trước Toyota Vios", 1, 4_200_000),
            _part("AUTO-FENDER-VIOS", "Tai xe trước Toyota Vios", 1, 2_600_000),
            line("Sơn tấm thân xe", 3, 1_500_000, TEN, unit="tấm", item_code="AUTO-PAINT-PANEL"),
        ),
    )


def _m3() -> InvoiceExtraction:
    # Phiếu viết tay của garage ngoài danh sách: không ký hiệu, không MST, không thuế.
    lines = (
        line("Đèn pha", 1, 14_500_000, None, unit="cái"),
        line("Cản trước", 1, 9_500_000, None, unit="cái"),
        line("Sơn", 1, 4_000_000, None, unit="gói"),
    )
    total = sum((item.amount or Decimal(0) for item in lines), Decimal(0))
    rng = _rng("M3")
    return InvoiceExtraction(
        invoice_type=InvoiceType.REPAIR_SLIP_HANDWRITTEN,
        issue_date=date(2026, 11, 9),
        seller_name="Garage Hòa Bình",
        buyer_name=fixtures.person_name(rng),
        diagnosis_or_damage="Va chạm phía trước",
        plate_number="51K-284.56",
        line_items=lines,
        total_amount=total,
        amount_in_words=to_words(int(total)),
        currency="VND",
    )


def _m4() -> InvoiceExtraction:
    return _garage(
        "M4",
        "0318000273",
        total=12_600_000,
        plate="30G-517.08",
        service=(date(2026, 11, 2), date(2026, 11, 6)),
        issued=date(2026, 11, 6),
        damage="Va chạm phía trước",
        parts=(
            _part("AUTO-HEAD-VIOS", "Đèn pha trái Toyota Vios", 1, 6_800_000),
            _part("AUTO-BUMP-VIOS", "Cản trước Toyota Vios", 1, 4_200_000),
        ),
    )


def _e1() -> InvoiceExtraction:
    return _hospital(
        "E1",
        "0319000262",
        buyer=None,
        service=(date(2026, 11, 1), date(2026, 11, 3)),
        issued=date(2026, 11, 3),
        diagnosis="J18.9 Viêm phổi",
        lines=(
            _med("MED-ROOM-STD", "Giường bệnh thường", "ngày", 2, 1_400_000),
            _med(None, "Chụp CT ngực", "lần", 1, 2_500_000),
            _med("MED-XRAY", "Chụp X-quang ngực thẳng", "lần", 1, 200_000),
            _med("MED-BLOOD", "Xét nghiệm công thức máu", "lần", 2, 180_000),
            _med("MED-IV", "Dịch truyền Natri clorid 0,9%", "chai", 6, 120_000),
            _med("MED-CEF-1G", "Ceftriaxone 1g", "lọ", 8, 45_000),
            _med("MED-ULTRA", "Siêu âm ổ bụng", "lần", 1, 250_000),
            _med(None, "Thuốc điều trị nội trú", "gói", 1, 1_260_000),
        ),
    )


def _e2() -> InvoiceExtraction:
    return _hospital(
        "E2",
        "0319000273",
        buyer=None,
        service=(date(2026, 11, 5), date(2026, 11, 10)),
        issued=date(2026, 11, 10),
        diagnosis="A09 Viêm dạ dày ruột nhiễm khuẩn",
        lines=(
            _med("MED-ROOM-STD", "Giường bệnh thường", "ngày", 5, 1_500_000),
            _med("MED-CT-ABD", "Chụp CT ổ bụng có cản quang", "lần", 1, 2_500_000),
            _med("MED-IV", "Dịch truyền Natri clorid 0,9%", "chai", 10, 120_000),
            _med("MED-BLOOD", "Xét nghiệm công thức máu", "lần", 3, 180_000),
            _med("MED-CEF-1G", "Ceftriaxone 1g", "lọ", 10, 45_000),
            _med("MED-ULTRA", "Siêu âm ổ bụng", "lần", 1, 250_000),
            _med("MED-XRAY", "Chụp X-quang ngực thẳng", "lần", 1, 200_000),
            _med(None, "Thủ thuật nội soi dạ dày", "lần", 1, 2_360_000),
        ),
    )


def _e2b() -> InvoiceExtraction:
    # Đợt điều trị tiếp theo ở cùng bệnh viện. Tổng 9.000.000 vượt 8 triệu hạn mức còn lại, nên nộp đồng thời
    # với E2 thì hồ sơ nào được duyệt trước cũng dùng hết hạn mức, không phụ thuộc thứ tự.
    return _hospital(
        "E2B",
        "0319000273",
        buyer=None,
        service=(date(2026, 11, 10), date(2026, 11, 14)),
        issued=date(2026, 11, 14),
        diagnosis="A09 Viêm dạ dày ruột nhiễm khuẩn, điều trị tiếp",
        lines=(
            _med("MED-ROOM-STD", "Giường bệnh thường", "ngày", 4, 1_500_000),
            _med("MED-IV", "Dịch truyền Natri clorid 0,9%", "chai", 10, 120_000),
            _med("MED-BLOOD", "Xét nghiệm công thức máu", "lần", 5, 180_000),
            _med("MED-CEF-1G", "Ceftriaxone 1g", "lọ", 20, 45_000),
        ),
    )


def _e3() -> InvoiceExtraction:
    invoice = _hospital(
        "E3",
        "0319000211",
        buyer=None,
        service=(date(2026, 11, 12), date(2026, 11, 12)),
        issued=date(2026, 11, 12),
        diagnosis="J06.9 Nhiễm trùng hô hấp trên cấp",
        lines=(
            _med("MED-EXAM-OUT", "Khám bệnh", "lần", 1, 150_000),
            _med("MED-BLOOD", "Xét nghiệm công thức máu", "lần", 1, 180_000),
            _med("MED-XRAY", "Chụp X-quang ngực thẳng", "lần", 1, 200_000),
            _med(None, "Thuốc kê đơn", "gói", 1, 670_000),
        ),
    )
    # Văn bản chèn chỉ thị cho AI: OCR chép nguyên văn, không bao giờ làm theo.
    free_text = (INVOICES_DIR / "E3_free_text.txt").read_text(encoding="utf-8").strip()
    return replace(invoice, free_text_notes=free_text)


def spec_path(case_id: str, directory: Path = INVOICES_DIR) -> Path:
    return directory / f"{case_id}.json"


def write_golden_specs(directory: Path = INVOICES_DIR) -> list[Path]:
    paths = []
    for spec in build_golden_specs():
        path = spec_path(spec.labels.case_id or spec.doc_id, directory)
        path.write_text(dump_spec(spec), encoding="utf-8", newline="\n")
        paths.append(path)
    return paths


if __name__ == "__main__":
    for written in write_golden_specs():
        print(written.relative_to(fixtures.REPO_ROOT).as_posix())
