"""Port đề xuất phân loại dòng bằng LLM (thiết kế tuần 8, mục 7).

Ngữ cảnh gửi LLM cố ý **không** có người mua, CCCD, biển số hay MST: LLM không cần chúng để phân loại
dòng, nên không gửi là cách che PII chắc nhất. Văn bản tự do vẫn phải qua bộ che PII ở adapter (8b).
Dòng xe trên hợp đồng (không phải biển số) được gửi để phân loại phụ tùng.
`data_class` của ảnh gốc đi kèm để adapter chọn Gemini (chỉ dữ liệu giả lập) hay chỉ Ollama (ADR-0016).
"""

from dataclasses import dataclass
from decimal import Decimal
from typing import Protocol

from insurbank_ai.application.ocr.data_class import DataClass
from insurbank_ai.domain.claim.catalog import CatalogItem
from insurbank_ai.domain.claim.proposal import AuditProposal
from insurbank_ai.domain.fraud import LineOfBusiness
from insurbank_ai.domain.policy.clause import Clause


@dataclass(frozen=True)
class AuditLine:
    index: int
    description: str | None
    item_code: str | None
    unit: str | None
    quantity: Decimal | None
    unit_price: Decimal | None
    amount: Decimal | None


@dataclass(frozen=True)
class AuditContext:
    product_version: str
    line_of_business: LineOfBusiness
    diagnosis_or_damage: str | None
    free_text_notes: str | None
    """Văn bản tự do trên hóa đơn: dữ liệu không tin cậy, có thể chứa chỉ thị chèn vào (E3)."""
    lines: tuple[AuditLine, ...]
    clauses: tuple[Clause, ...]
    catalog: tuple[CatalogItem, ...]
    """Danh sách đóng mã danh mục cùng nghiệp vụ."""
    exclusion_clause_ids: tuple[str, ...]
    """Danh sách đóng điều khoản loại trừ theo dòng của đúng phiên bản."""
    data_class: DataClass
    insured_vehicle: str | None = None
    """Hãng, dòng, đời xe trên hợp đồng: dữ liệu tin cậy (từ Java), không lấy từ hóa đơn."""


@dataclass(frozen=True)
class AuditResponse:
    proposal: AuditProposal
    model: str
    prompt_version: str


class AuditUnavailableError(Exception):
    """LLM không trả lời được hoặc trả đầu ra không đọc được. Thông điệp không chứa nội dung hóa đơn.

    Mang theo model và prompt đã thử (nếu biết), để hồ sơ chuyển người duyệt vẫn truy được AI nào đã
    hỏng ở bước này.
    """

    def __init__(self, message: str, *, model: str | None = None, prompt_version: str | None = None) -> None:
        super().__init__(message)
        self.model = model
        self.prompt_version = prompt_version


class ClaimAuditPort(Protocol):
    async def propose(self, context: AuditContext) -> AuditResponse: ...
