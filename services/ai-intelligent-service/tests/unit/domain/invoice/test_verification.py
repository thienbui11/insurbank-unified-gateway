"""Chuyển kết quả tra cứu thành findings và quyết định cần người xem xét."""

import pytest

from insurbank_ai.domain.invoice.validation import Finding, FindingCode
from insurbank_ai.domain.invoice.verification import (
    FieldMismatch,
    VerificationResult,
    VerificationStatus,
    needs_review,
    verification_findings,
)


def _codes(result: VerificationResult) -> list[tuple[FindingCode, str]]:
    return [(f.code, f.field) for f in verification_findings(result)]


@pytest.mark.parametrize(
    ("result", "expected"),
    [
        (VerificationResult(VerificationStatus.VERIFIED), []),
        (VerificationResult(VerificationStatus.NOT_ELIGIBLE), []),
        (VerificationResult(VerificationStatus.NOT_FOUND), [(FindingCode.EINVOICE_NOT_FOUND, "invoice_no")]),
        (
            VerificationResult(VerificationStatus.UNAVAILABLE),
            [(FindingCode.EINVOICE_UNAVAILABLE, "einvoice")],
        ),
        (
            VerificationResult(
                VerificationStatus.MISMATCH,
                (
                    FieldMismatch("issue_date", "2026-10-05", "2026-10-06"),
                    FieldMismatch("total_amount", "100", "900"),
                ),
            ),
            [(FindingCode.EINVOICE_MISMATCH, "issue_date"), (FindingCode.EINVOICE_MISMATCH, "total_amount")],
        ),
    ],
)
def test_each_status_maps_to_findings(
    result: VerificationResult, expected: list[tuple[FindingCode, str]]
) -> None:
    assert _codes(result) == expected


def test_mismatch_finding_carries_registered_and_read_values() -> None:
    result = VerificationResult(VerificationStatus.MISMATCH, (FieldMismatch("total_amount", "100", "900"),))
    (finding,) = verification_findings(result)
    assert (finding.expected, finding.actual) == ("100", "900")


def test_unavailable_always_requires_review() -> None:
    findings = verification_findings(VerificationResult(VerificationStatus.UNAVAILABLE))
    assert needs_review(findings) == (True, ("EINVOICE_UNAVAILABLE",))


def test_not_eligible_does_not_require_review() -> None:
    findings = verification_findings(VerificationResult(VerificationStatus.NOT_ELIGIBLE))
    assert needs_review(findings) == (False, ())


def test_review_reasons_are_unique_and_keep_order() -> None:
    def f(code: FindingCode) -> Finding:
        return Finding(code, "x", None, None, "m")

    findings = [
        f(FindingCode.EINVOICE_MISMATCH),
        f(FindingCode.VAT_MISMATCH),
        f(FindingCode.EINVOICE_MISMATCH),
    ]
    assert needs_review(findings) == (True, ("EINVOICE_MISMATCH", "VAT_MISMATCH"))
