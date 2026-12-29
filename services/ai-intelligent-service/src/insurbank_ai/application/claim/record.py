"""Bản ghi JSON của một kết quả thẩm định (thiết kế tuần 8, mục 12).

Đây là thứ được lưu vào `claim_assessments.result` và trả qua API, cùng cách với `ocr_job.result`:

- cây JSON thuần (dict/list/str/int/bool/None), khóa snake_case; API đổi sang camelCase ở biên;
- tiền là chuỗi thập phân (`decimal_string`), không bao giờ là số thực;
- không có số giấy tờ của người mua: Policy lưu báo cáo và hiện cho người duyệt, cả hai nơi đều giữ lâu dài.
  Che ở đây chứ không trước khi thẩm định: luật của domain đọc mô tả dòng như in trên hóa đơn;
- giữ đủ lý do, điều chỉnh tiền, tín hiệu và vết kiểm toán LLM để giải thích lại quyết định sau này.
"""

from decimal import Decimal
from typing import Final

from insurbank_ai.application.claim.assess_claim import AssessClaimResult
from insurbank_ai.application.ocr.codec import decimal_string
from insurbank_ai.domain.pii.masking import mask_pii

CURRENCY: Final = "VND"


def _money(value: Decimal | None) -> str | None:
    return None if value is None else decimal_string(value)


def assessment_record(result: AssessClaimResult, buyer_citizen_id: str | None = None) -> dict[str, object]:
    assessment = result.assessment
    coverage = assessment.coverage
    descriptions = {
        line.description: mask_pii(line.description, buyer_citizen_id)
        for line in (() if coverage is None else coverage.lines)
        if line.description
    }

    def detail(text: str) -> str:
        """Câu giải thích có trích mô tả dòng. Chỉ thay đúng đoạn trích: câu còn có mã hồ sơ và số tiền."""
        for printed, masked in sorted(descriptions.items(), key=lambda item: -len(item[0])):
            text = text.replace(printed, masked)
        return text

    fraud = assessment.fraud
    audit = result.audit
    return {
        "claim_id": result.claim_id,
        "product_version": audit.product_version,
        "decision": assessment.decision.value,
        "claimed_amount": _money(assessment.claimed_amount),
        "covered_amount": _money(assessment.covered_amount),
        "approved_amount": _money(assessment.approved_amount),
        "currency": CURRENCY,
        "claim_kind": None if coverage is None else coverage.kind.value,
        "fraud": None
        if fraud is None
        else {
            "score": fraud.score,
            "routing": fraud.routing.value,
            "signals": [
                {"code": s.code.value, "weight": s.weight, "evidence": s.evidence} for s in fraud.signals
            ],
        },
        "reasons": [
            {"code": str(r.code), "clause_id": r.clause_id, "detail": detail(r.detail)}
            for r in assessment.reasons
        ],
        "cited_clauses": list(assessment.cited_clauses),
        "lines": []
        if coverage is None
        else [
            {
                "index": line.index,
                "description": descriptions.get(line.description or "", line.description),
                "claimed_amount": decimal_string(line.claimed),
                "covered_amount": decimal_string(line.covered),
                "item_code": line.item_code,
                "code_source": None if line.code_source is None else line.code_source.value,
                "category": line.category.value,
                "exclusion_clause_id": line.exclusion_clause_id,
            }
            for line in coverage.lines
        ],
        "adjustments": []
        if coverage is None
        else [
            {"code": a.code.value, "clause_id": a.clause_id, "detail": detail(a.detail)}
            for a in coverage.adjustments
        ],
        "customer_action": None if assessment.customer_action is None else assessment.customer_action.value,
        "customer_message": assessment.customer_message,
        "audit": {
            "status": audit.status.value,
            "context_clauses": list(audit.context_clauses),
            "model": audit.model,
            "prompt_version": audit.prompt_version,
            "problem": audit.problem,
            "narrative_reason": audit.narrative_reason,
        },
    }
