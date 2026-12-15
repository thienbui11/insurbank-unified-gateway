"""Quyết định thẩm định, điều khoản trích dẫn và thư gửi khách (thiết kế tuần 8, mục 6).

Thứ tự cổng (dừng ở cổng đầu tiên khớp):

1. OCR không đọc chắc tiền → người duyệt + yêu cầu chụp lại, không tính gì.
2. Fraud ≥ 60 → SIU, chi 0.
3. Loại trừ toàn hồ sơ (cồn, bằng lái) → từ chối, chi 0.
4. Đề xuất LLM không dùng được → người duyệt, không đề xuất số tiền (chưa biết dòng nào bị loại trừ).
5. Fraud 30–59 → người duyệt; giữ số tiền khi tín hiệu đặt câu hỏi về điều kiện được bồi thường.
6. Còn lại → APPROVE / PARTIAL / REJECT theo số tiền.

Mọi điều khoản trích dẫn gắn với một lý do do code sinh; LLM không tự thêm điều khoản.
Thư gửi khách là mẫu cố định theo quyết định và không bao giờ dùng chữ "gian lận".
"""

from collections.abc import Sequence
from dataclasses import dataclass
from decimal import Decimal
from enum import StrEnum
from typing import Final

from insurbank_ai.domain.claim.coverage import Coverage
from insurbank_ai.domain.fraud import NEAR_LIMIT_RATIO, FraudResult, Routing, SignalCode
from insurbank_ai.domain.invoice.amounts import format_vnd
from insurbank_ai.domain.invoice.extraction import InvoiceExtraction
from insurbank_ai.domain.policy.benefits import MotorSchedule, Schedule

OCR_TOTAL_MIN_CONFIDENCE: Final = 0.9
"""Độ tin cậy đã hiệu chỉnh (tuần 6) tối thiểu của `total_amount` để tính tiền tự động (*Claude chọn*)."""

ELIGIBILITY_SIGNALS: Final = frozenset({SignalCode.EARLY_CLAIM, SignalCode.DATE_INCONSISTENT})
"""Tín hiệu đặt câu hỏi về điều kiện được bồi thường: có chúng thì người duyệt chưa có số tiền đề xuất."""


class Decision(StrEnum):
    APPROVE = "APPROVE"
    PARTIAL = "PARTIAL"
    REJECT = "REJECT"
    MANUAL_REVIEW = "MANUAL_REVIEW"
    SIU_REFERRAL = "SIU_REFERRAL"


class CustomerAction(StrEnum):
    REQUEST_RESUBMIT_IMAGE = "REQUEST_RESUBMIT_IMAGE"


class GateCode(StrEnum):
    OCR_UNREADABLE = "OCR_UNREADABLE"
    FRAUD_SIU_REFERRAL = "FRAUD_SIU_REFERRAL"
    FRAUD_MANUAL_REVIEW = "FRAUD_MANUAL_REVIEW"
    EXCLUDED_ALCOHOL = "EXCLUDED_ALCOHOL"
    EXCLUDED_NO_LICENCE = "EXCLUDED_NO_LICENCE"
    AUDIT_UNAVAILABLE = "AUDIT_UNAVAILABLE"
    AMOUNT_HELD = "AMOUNT_HELD"
    BENEFIT = "BENEFIT"
    """Quyền lợi dùng để tính tiền (hạng mục nội trú, ngoại trú, phạm vi xe...)."""


@dataclass(frozen=True)
class Reason:
    code: str
    """Mã cổng (`GateCode`), mã điều chỉnh tiền (`AdjustmentCode`) hoặc mã tín hiệu (`SignalCode`)."""
    clause_id: str | None
    detail: str


@dataclass(frozen=True)
class ClaimAssessment:
    decision: Decision
    claimed_amount: Decimal | None
    covered_amount: Decimal | None
    approved_amount: Decimal | None
    """Số đề xuất chi. `None`: chưa có số (ảnh không đọc được, LLM lỗi, hoặc giữ lại chờ xác minh)."""
    fraud: FraudResult | None
    reasons: tuple[Reason, ...]
    cited_clauses: tuple[str, ...]
    coverage: Coverage | None
    customer_action: CustomerAction | None
    customer_message: str


class InvariantViolationError(RuntimeError):
    """Bất biến tiền bị vi phạm: lỗi lập trình, không bao giờ trả kết quả này ra ngoài."""


def _decimal_vi(value: float) -> str:
    return f"{value:.2f}".replace(".", ",")


def ocr_gate(invoice: InvoiceExtraction, total_amount_confidence: float | None) -> str | None:
    """Lý do không tính tiền tự động được, hoặc `None` nếu đọc đủ chắc.

    Độ tin cậy `None` (không có bảng hiệu chỉnh cho model) không chặn: không có số đo thì không có căn
    cứ để chặn, và bộ kiểm tra cứng của tuần 5 vẫn chạy.
    """
    if invoice.total_amount is None:
        return "Không đọc được tổng tiền trên hóa đơn"
    if total_amount_confidence is not None and total_amount_confidence < OCR_TOTAL_MIN_CONFIDENCE:
        return (
            f"Độ tin cậy đọc tổng tiền {_decimal_vi(total_amount_confidence)} "
            f"dưới {_decimal_vi(OCR_TOTAL_MIN_CONFIDENCE)}"
        )
    if not invoice.line_items:
        return "Không đọc được dòng chi phí nào"
    unreadable = [str(i + 1) for i, line in enumerate(invoice.line_items) if line.amount is None]
    if unreadable:
        return f"Không đọc được số tiền ở dòng {', '.join(unreadable)}"
    return None


def whole_claim_exclusion(
    schedule: Schedule, *, alcohol_mg_per_l: float | None, driver_licence_valid: bool | None
) -> Reason | None:
    """Loại trừ toàn hồ sơ từ dữ kiện có cấu trúc. Chỉ quy tắc xe có hai loại trừ này.

    Cồn: mọi nồng độ dương là vượt mức luật định với người lái ô tô ở Việt Nam (mức cho phép là 0).
    """
    if not isinstance(schedule, MotorSchedule):
        return None
    if alcohol_mg_per_l is not None and alcohol_mg_per_l > 0:
        return Reason(
            GateCode.EXCLUDED_ALCOHOL,
            schedule.alcohol_exclusion_clause,
            f"Biên bản ghi nồng độ cồn {_decimal_vi(alcohol_mg_per_l)} mg/l khí thở",
        )
    if driver_licence_valid is False:
        return Reason(
            GateCode.EXCLUDED_NO_LICENCE,
            schedule.licence_exclusion_clause,
            "Người lái không có giấy phép lái xe hợp lệ",
        )
    return None


def decide(
    schedule: Schedule,
    claimed: Decimal | None,
    *,
    ocr_problem: str | None,
    fraud: FraudResult | None,
    exclusion: Reason | None,
    audit_problem: str | None,
    coverage: Coverage | None,
) -> ClaimAssessment:
    if ocr_problem is not None:
        return _finish(
            Decision.MANUAL_REVIEW,
            None,
            None,
            None,
            None,
            [Reason(GateCode.OCR_UNREADABLE, schedule.invoice_clause, ocr_problem)],
            None,
            CustomerAction.REQUEST_RESUBMIT_IMAGE,
        )
    if fraud is None:
        raise ValueError("Thiếu Fraud Score khi hóa đơn đọc được")
    signal_reasons = _signal_reasons(schedule, fraud, coverage)

    if fraud.routing is Routing.SIU_REFERRAL:
        gate = Reason(GateCode.FRAUD_SIU_REFERRAL, None, f"Fraud Score {fraud.score} từ ngưỡng 60")
        covered = coverage.covered if coverage else None
        return _finish(
            Decision.SIU_REFERRAL, claimed, covered, Decimal(0), fraud, [gate, *signal_reasons], coverage
        )

    if exclusion is not None:
        return _finish(
            Decision.REJECT, claimed, Decimal(0), Decimal(0), fraud, [exclusion, *signal_reasons], coverage
        )

    if audit_problem is not None or coverage is None:
        gate = Reason(GateCode.AUDIT_UNAVAILABLE, None, audit_problem or "Không có kết quả tính tiền")
        return _finish(Decision.MANUAL_REVIEW, claimed, None, None, fraud, [gate, *signal_reasons], None)

    money_reasons = [Reason(a.code, a.clause_id, a.detail) for a in coverage.adjustments]
    benefit_reasons = [
        Reason(GateCode.BENEFIT, clause, "Quyền lợi áp dụng") for clause in coverage.benefit_clauses
    ]
    reasons = [*benefit_reasons, *money_reasons, *signal_reasons]

    if fraud.routing is Routing.MANUAL_REVIEW:
        review = Reason(GateCode.FRAUD_MANUAL_REVIEW, None, f"Fraud Score {fraud.score} trong khoảng 30-59")
        held = [s for s in fraud.signals if s.code in ELIGIBILITY_SIGNALS]
        approved: Decimal | None = coverage.approved
        if held:
            approved = None
            codes = ", ".join(s.code for s in held)
            reasons.append(
                Reason(
                    GateCode.AMOUNT_HELD,
                    schedule.signal_clauses.get(held[0].code),
                    f"Giữ số tiền chờ xác minh điều kiện được bồi thường ({codes})",
                )
            )
        return _finish(
            Decision.MANUAL_REVIEW, claimed, coverage.covered, approved, fraud, [review, *reasons], coverage
        )

    if coverage.covered == coverage.claimed:
        decision = Decision.APPROVE
    elif coverage.covered > 0:
        decision = Decision.PARTIAL
    else:
        decision = Decision.REJECT
    return _finish(decision, claimed, coverage.covered, coverage.approved, fraud, reasons, coverage)


def _signal_reasons(schedule: Schedule, fraud: FraudResult, coverage: Coverage | None) -> list[Reason]:
    reasons: list[Reason] = []
    for signal in fraud.signals:
        if signal.code is SignalCode.NEAR_LIMIT and coverage is not None:
            hits = [u for u in coverage.usages if u.usage.claimed >= u.usage.cap * NEAR_LIMIT_RATIO]
            reasons.extend(Reason(signal.code, u.clause_id, signal.evidence) for u in hits)
            if hits:
                continue
        reasons.append(Reason(signal.code, schedule.signal_clauses.get(signal.code), signal.evidence))
    return reasons


def _finish(
    decision: Decision,
    claimed: Decimal | None,
    covered: Decimal | None,
    approved: Decimal | None,
    fraud: FraudResult | None,
    reasons: Sequence[Reason],
    coverage: Coverage | None,
    action: CustomerAction | None = None,
) -> ClaimAssessment:
    cited = tuple(sorted({r.clause_id for r in reasons if r.clause_id}))
    result = ClaimAssessment(
        decision=decision,
        claimed_amount=claimed,
        covered_amount=covered,
        approved_amount=approved,
        fraud=fraud,
        reasons=tuple(reasons),
        cited_clauses=cited,
        coverage=coverage,
        customer_action=action,
        customer_message=_customer_message(decision, claimed, approved, cited, action),
    )
    _check_invariants(result)
    return result


def _check_invariants(result: ClaimAssessment) -> None:
    claimed, covered, approved = result.claimed_amount, result.covered_amount, result.approved_amount
    problems: list[str] = []
    if approved is not None and approved < 0:
        problems.append(f"approved {approved} âm")
    if approved is not None and claimed is not None and approved > claimed:
        problems.append(f"approved {approved} vượt claimed {claimed}")
    if approved is not None and covered is not None and approved > covered:
        problems.append(f"approved {approved} vượt covered {covered}")
    if covered is not None and claimed is not None and covered > claimed:
        problems.append(f"covered {covered} vượt claimed {claimed}")
    if result.decision in (Decision.SIU_REFERRAL, Decision.REJECT) and approved != 0:
        problems.append(f"{result.decision} phải có approved 0, đang là {approved}")
    if problems:
        raise InvariantViolationError("; ".join(problems))


def _customer_message(
    decision: Decision,
    claimed: Decimal | None,
    approved: Decimal | None,
    cited: tuple[str, ...],
    action: CustomerAction | None,
) -> str:
    basis = f" Căn cứ: điều khoản {', '.join(cited)}." if cited else ""
    if action is CustomerAction.REQUEST_RESUBMIT_IMAGE:
        return (
            "Ảnh hóa đơn chưa đủ rõ để đọc chính xác số tiền. Quý khách vui lòng chụp lại ảnh hóa đơn "
            "đủ sáng, thẳng và rõ nét rồi gửi lại." + basis
        )
    if decision is Decision.APPROVE and approved is not None:
        return (
            f"Yêu cầu bồi thường được chấp thuận. Số tiền dự kiến chi trả: {format_vnd(approved)} đồng."
            + basis
        )
    if decision is Decision.PARTIAL and approved is not None and claimed is not None:
        return (
            f"Yêu cầu bồi thường được chấp thuận một phần: dự kiến chi trả {format_vnd(approved)} đồng "
            f"trên {format_vnd(claimed)} đồng yêu cầu." + basis
        )
    if decision is Decision.REJECT:
        return "Rất tiếc, chi phí trong yêu cầu không thuộc phạm vi chi trả của hợp đồng." + basis
    if decision is Decision.SIU_REFERRAL:
        return (
            "Hồ sơ cần được xác minh bổ sung trước khi xử lý. Chúng tôi sẽ liên hệ Quý khách "
            "nếu cần thêm giấy tờ."
        )
    return "Hồ sơ đang được chuyên viên xem xét. Chúng tôi sẽ thông báo kết quả trong thời gian sớm nhất."
