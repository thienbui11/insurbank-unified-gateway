"""Hậu kiểm đề xuất phân loại dòng của LLM (thiết kế tuần 8, mục 7)."""

from decimal import Decimal

import pytest

from insurbank_ai.domain.claim.proposal import (
    AuditProposal,
    LineProposal,
    ProposalRejectedError,
    accept_proposal,
)
from insurbank_ai.domain.invoice.extraction import LineItem

LINES = (
    LineItem(description="Khám bệnh", item_code="MED-EXAM-OUT", amount=Decimal(150_000)),
    LineItem(description="Amoxicillin 500mg", amount=Decimal(730_000)),
    LineItem(description="Thực phẩm chức năng", amount=Decimal(850_000)),
)
CODES = frozenset({"MED-EXAM-OUT", "MED-AMOX", "MED-BLOOD"})
EXCLUSIONS = ("SK-5.1", "SK-5.2", "SK-5.3")


def _proposal(*lines: LineProposal, points: int = 0) -> AuditProposal:
    return AuditProposal(lines=lines, narrative_points=points, narrative_reason="")


def _accept(proposal: AuditProposal) -> object:
    return accept_proposal(proposal, LINES, CODES, EXCLUSIONS)


def test_accepts_exclusion_and_code_for_unprinted_line() -> None:
    proposal = _proposal(
        LineProposal(0),
        LineProposal(1, item_code="MED-AMOX"),
        LineProposal(2, exclusion_clause_id="SK-5.1"),
        points=3,
    )

    accepted = accept_proposal(proposal, LINES, CODES, EXCLUSIONS)

    assert accepted.exclusions == {2: "SK-5.1"}
    assert accepted.classified_item_codes == {1: "MED-AMOX"}
    assert accepted.narrative_points == 3


def test_printed_code_wins_over_a_proposed_code() -> None:
    proposal = _proposal(LineProposal(0, item_code="MED-BLOOD"), LineProposal(1), LineProposal(2))

    accepted = accept_proposal(proposal, LINES, CODES, EXCLUSIONS)

    assert accepted.classified_item_codes == {}


@pytest.mark.parametrize(
    ("lines", "problem"),
    [
        ((LineProposal(0), LineProposal(1)), "thiếu dòng 2"),
        ((LineProposal(0), LineProposal(1), LineProposal(2), LineProposal(3)), "dòng 3 không tồn tại"),
        ((LineProposal(0), LineProposal(1), LineProposal(1), LineProposal(2)), "dòng 1 lặp"),
        ((LineProposal(0), LineProposal(1, item_code="MED-FAKE"), LineProposal(2)), "MED-FAKE"),
        ((LineProposal(0), LineProposal(1), LineProposal(2, exclusion_clause_id="SK-4.1")), "SK-4.1"),
        ((LineProposal(0), LineProposal(1), LineProposal(2, exclusion_clause_id="XE-5.4")), "XE-5.4"),
    ],
)
def test_rejects_the_whole_proposal_on_any_violation(lines: tuple[LineProposal, ...], problem: str) -> None:
    with pytest.raises(ProposalRejectedError) as raised:
        _accept(_proposal(*lines))

    assert any(problem in p for p in raised.value.problems)


@pytest.mark.parametrize("points", [-1, 11])
def test_rejects_narrative_points_outside_zero_to_ten(points: int) -> None:
    with pytest.raises(ProposalRejectedError, match="điểm tường thuật"):
        _accept(_proposal(LineProposal(0), LineProposal(1), LineProposal(2), points=points))


@pytest.mark.parametrize("points", [0, 10])
def test_accepts_narrative_points_at_the_bounds(points: int) -> None:
    proposal = _proposal(LineProposal(0), LineProposal(1), LineProposal(2), points=points)

    assert accept_proposal(proposal, LINES, CODES, EXCLUSIONS).narrative_points == points


def test_proposal_for_an_invoice_without_lines_is_empty() -> None:
    accepted = accept_proposal(_proposal(), (), CODES, EXCLUSIONS)

    assert accepted.exclusions == {} and accepted.classified_item_codes == {}
