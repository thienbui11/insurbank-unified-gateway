"""Đề xuất phân loại dòng của LLM và bước hậu kiểm bằng code (thiết kế tuần 8, mục 7).

LLM chỉ được chọn trong hai danh sách đóng: mã danh mục cùng nghiệp vụ và điều khoản loại trừ theo dòng
của đúng phiên bản quy tắc. Đề xuất có **bất kỳ** vi phạm nào thì bị loại cả gói: một đề xuất đã sai một
chỗ thì không có lý do tin các chỗ còn lại, và hồ sơ chuyển người duyệt thay vì được tính tiền.

Không có trường số tiền hay quyết định nào ở đây: số tiền luôn do code tính.
"""

from collections.abc import Collection, Mapping, Sequence
from dataclasses import dataclass

from insurbank_ai.domain.fraud import LLM_MAX_POINTS
from insurbank_ai.domain.invoice.extraction import LineItem


@dataclass(frozen=True)
class LineProposal:
    index: int
    item_code: str | None = None
    exclusion_clause_id: str | None = None
    reason: str = ""


@dataclass(frozen=True)
class AuditProposal:
    lines: tuple[LineProposal, ...]
    narrative_points: int = 0
    narrative_reason: str = ""


@dataclass(frozen=True)
class AcceptedProposal:
    exclusions: Mapping[int, str]
    """Chỉ số dòng → điều khoản loại trừ."""
    classified_item_codes: Mapping[int, str]
    """Chỉ số dòng → mã danh mục, chỉ cho dòng không in mã (mã in sẵn luôn thắng)."""
    narrative_points: int
    narrative_reason: str


class ProposalRejectedError(ValueError):
    def __init__(self, problems: Sequence[str]) -> None:
        super().__init__("Đề xuất LLM bị loại: " + "; ".join(problems))
        self.problems = tuple(problems)


def accept_proposal(
    proposal: AuditProposal,
    invoice_lines: Sequence[LineItem],
    allowed_item_codes: Collection[str],
    allowed_exclusions: Collection[str],
) -> AcceptedProposal:
    """Trả đề xuất đã kiểm, hoặc ném `ProposalRejectedError` liệt kê mọi vi phạm."""
    problems: list[str] = []
    seen: set[int] = set()
    for line in proposal.lines:
        if not 0 <= line.index < len(invoice_lines):
            problems.append(f"dòng {line.index} không tồn tại")
            continue
        if line.index in seen:
            problems.append(f"dòng {line.index} lặp")
        seen.add(line.index)
        if line.item_code is not None and line.item_code not in allowed_item_codes:
            problems.append(f"dòng {line.index}: mã {line.item_code} ngoài danh mục")
        if line.exclusion_clause_id is not None and line.exclusion_clause_id not in allowed_exclusions:
            problems.append(f"dòng {line.index}: {line.exclusion_clause_id} không phải điều khoản loại trừ")
    problems.extend(f"thiếu dòng {i}" for i in range(len(invoice_lines)) if i not in seen)
    if not 0 <= proposal.narrative_points <= LLM_MAX_POINTS:
        problems.append(f"điểm tường thuật {proposal.narrative_points} ngoài [0, {LLM_MAX_POINTS}]")
    if problems:
        raise ProposalRejectedError(problems)

    return AcceptedProposal(
        exclusions={p.index: p.exclusion_clause_id for p in proposal.lines if p.exclusion_clause_id},
        classified_item_codes={
            p.index: p.item_code
            for p in proposal.lines
            if p.item_code and not invoice_lines[p.index].item_code
        },
        narrative_points=proposal.narrative_points,
        narrative_reason=proposal.narrative_reason,
    )
