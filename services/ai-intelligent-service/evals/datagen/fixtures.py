"""Dữ liệu hư cấu cho bộ sinh: người bán, danh mục hàng, tên người, chẩn đoán (GĐ-1).

Mọi giá trị đều bịa. CCCD dùng mã tỉnh 099 (không có tỉnh nào mang mã này) để nhìn là biết giả.
"""

import csv
import hashlib
import json
import random
import string
from dataclasses import dataclass
from decimal import Decimal
from functools import cache
from pathlib import Path
from typing import Final

from insurbank_ai.domain.invoice.extraction import InvoiceType

REPO_ROOT: Final = Path(__file__).resolve().parents[4]
MOCK_DATA: Final = REPO_ROOT / "mock-data"
SELLERS_PATH: Final = MOCK_DATA / "claims" / "sellers.json"
PRICE_REFERENCE_PATH: Final = MOCK_DATA / "price_reference.csv"

FAKE_PROVINCE_CODE: Final = "099"


@dataclass(frozen=True)
class Seller:
    kind: InvoiceType
    name: str
    tax_code: str
    symbol_suffix: str
    address: str


@dataclass(frozen=True)
class CatalogItem:
    item_code: str
    description: str
    unit: str
    reference_price: Decimal
    inpatient_only: bool = False


@cache
def load_sellers(path: Path = SELLERS_PATH) -> tuple[Seller, ...]:
    data = json.loads(path.read_text(encoding="utf-8"))
    return tuple(
        Seller(InvoiceType(s["kind"]), s["name"], s["tax_code"], s["symbol_suffix"], s["address"])
        for s in data["sellers"]
    )


def seller_by_tax_code(tax_code: str) -> Seller:
    for seller in load_sellers():
        if seller.tax_code == tax_code:
            return seller
    raise KeyError(tax_code)


@cache
def reference_prices(path: Path = PRICE_REFERENCE_PATH) -> dict[str, Decimal]:
    with path.open(encoding="utf-8", newline="") as handle:
        return {row["item_code"]: Decimal(row["reference_price_vnd"]) for row in csv.DictReader(handle)}


# Mô tả in trên hóa đơn và đơn vị tính; giá tham chiếu lấy từ price_reference.csv.
_HOSPITAL_ITEMS: Final = (
    ("MED-EXAM-OUT", "Khám bệnh", "lần", False),
    ("MED-BLOOD", "Xét nghiệm công thức máu", "lần", False),
    ("MED-XRAY", "Chụp X-quang ngực thẳng", "lần", False),
    ("MED-ULTRA", "Siêu âm ổ bụng", "lần", False),
    ("MED-PARA", "Paracetamol 500mg", "viên", False),
    ("MED-CEF-1G", "Ceftriaxone 1g", "lọ", False),
    ("MED-IV", "Dịch truyền Natri clorid 0,9%", "chai", True),
    ("MED-ROOM-STD", "Giường bệnh thường", "ngày", True),
    ("MED-CT-ABD", "Chụp CT ổ bụng có cản quang", "lần", True),
)
_GARAGE_ITEMS: Final = (
    ("AUTO-HEAD-VIOS", "Đèn pha trái Toyota Vios", "cái", False),
    ("AUTO-BUMP-VIOS", "Cản trước Toyota Vios", "cái", False),
    ("AUTO-MIRROR-VIOS", "Gương chiếu hậu Toyota Vios", "cái", False),
    ("AUTO-FENDER-VIOS", "Tai xe trước Toyota Vios", "cái", False),
    ("AUTO-WINDSHIELD-VIOS", "Kính chắn gió Toyota Vios", "tấm", False),
    ("AUTO-DOOR-VIOS", "Cánh cửa sau Toyota Vios", "cái", False),
    ("AUTO-PAINT-PANEL", "Sơn tấm thân xe", "tấm", False),
)
LABOR_CODE: Final = "AUTO-LABOR-HR"


def catalog(kind: InvoiceType) -> tuple[CatalogItem, ...]:
    prices = reference_prices()
    items = _HOSPITAL_ITEMS if kind is InvoiceType.HOSPITAL else _GARAGE_ITEMS
    return tuple(
        CatalogItem(code, text, unit, prices[code], inpatient) for code, text, unit, inpatient in items
    )


def labor_item() -> CatalogItem:
    return CatalogItem(LABOR_CODE, "Nhân công sửa chữa", "giờ", reference_prices()[LABOR_CODE])


FAMILY_NAMES: Final = (
    "Nguyễn",
    "Trần",
    "Lê",
    "Phạm",
    "Hoàng",
    "Huỳnh",
    "Phan",
    "Vũ",
    "Võ",
    "Đặng",
    "Bùi",
    "Đỗ",
)
MIDDLE_NAMES: Final = ("Văn", "Thị", "Minh", "Quốc", "Thanh", "Ngọc", "Hữu", "Thu", "Đức", "Bảo")
GIVEN_NAMES: Final = (
    "An",
    "Bình",
    "Châu",
    "Dũng",
    "Giang",
    "Hạnh",
    "Khôi",
    "Linh",
    "Nhung",
    "Phúc",
    "Quyên",
    "Sơn",
    "Tâm",
    "Uyên",
    "Vy",
    "Yến",
    "Thảo",
    "Long",
    "Hiếu",
    "Trâm",
)

DIAGNOSES_OUTPATIENT: Final = (
    "J02.9 Viêm họng cấp",
    "J06.9 Nhiễm trùng hô hấp trên cấp",
    "K29.7 Viêm dạ dày",
    "H10.9 Viêm kết mạc",
    "M54.5 Đau thắt lưng",
)
DIAGNOSES_INPATIENT: Final = (
    "J18.9 Viêm phổi",
    "A97.0 Sốt xuất huyết Dengue",
    "K35.8 Viêm ruột thừa cấp",
    "A09 Viêm dạ dày ruột nhiễm khuẩn",
    "N10 Viêm thận bể thận cấp",
)
DAMAGES: Final = (
    "Va chạm phía trước",
    "Trầy xước thân xe bên phải",
    "Vỡ kính chắn gió do đá văng",
    "Móp cửa sau bên trái",
    "Va quệt gương chiếu hậu",
)
PLATE_PREFIXES: Final = ("51K", "51H", "30G", "29A", "43A", "65A")


def person_name(rng: random.Random) -> str:
    return f"{rng.choice(FAMILY_NAMES)} {rng.choice(MIDDLE_NAMES)} {rng.choice(GIVEN_NAMES)}"


def citizen_id(rng: random.Random) -> str:
    """CCCD 12 chữ số hư cấu: mã tỉnh 099 không tồn tại."""
    return FAKE_PROVINCE_CODE + "".join(rng.choice(string.digits) for _ in range(9))


def plate_number(rng: random.Random) -> str:
    digits = "".join(rng.choice(string.digits) for _ in range(5))
    return f"{rng.choice(PLATE_PREFIXES)}-{digits[:3]}.{digits[3:]}"


def invoice_no(rng: random.Random) -> str:
    return f"{rng.randrange(1, 99_999_999):08d}"


def lookup_code(seller: Seller, year: int, rng: random.Random) -> str:
    alphabet = string.ascii_uppercase + string.digits
    return f"{seller.symbol_suffix}{year}-{''.join(rng.choice(alphabet) for _ in range(6))}"


def tax_authority_code(doc_id: str) -> str:
    """Mã của cơ quan thuế hư cấu (34 ký tự), tất định theo `doc_id`."""
    return "00" + hashlib.sha256(f"cqt:{doc_id}".encode()).hexdigest()[:32].upper()


def unknown_tax_code(rng: random.Random) -> str:
    """MST đúng định dạng nhưng không có trong danh mục người bán."""
    known = {seller.tax_code for seller in load_sellers()}
    while True:
        candidate = "0399" + "".join(rng.choice(string.digits) for _ in range(6))
        if candidate not in known:
            return candidate
