"""Thẩm định 12 ca golden với LLM chat thật (marker `evals`, không chạy mặc định; thiết kế tuần 8, mục 9).

    CHAT_PROVIDER=ollama uv run pytest -m evals tests/evals/test_claim_audit_llm.py -s
    # Ollama chỉ có CPU: mỗi ca 30-120 giây, nạp model lần đầu lâu hơn; nới cả hai trần thời gian
    CHAT_PROVIDER=ollama CLAIM_AUDIT_TIMEOUT_SECONDS=300 OLLAMA_TIMEOUT_SECONDS=300 uv run pytest -m evals ...
    CHAT_PROVIDER=gemini uv run pytest -m evals tests/evals/test_claim_audit_llm.py -s   # cần GEMINI_API_KEY

Hóa đơn lấy thẳng từ đặc tả golden (không qua OCR), để đo riêng bước LLM. Điều kiện đạt chỉ là LLM luôn
trả đề xuất dùng được (không UNAVAILABLE, không REJECTED): schema danh sách đóng phải làm việc đó.
Độ khớp với golden (quyết định, số tiền duyệt, điểm) được in ra để ghi vào báo cáo, không phải điều kiện
đạt/trượt, vì model thay đổi theo thời gian.
"""

import time
from typing import Any

import httpx
import pytest
from prometheus_client import CollectorRegistry

from insurbank_ai.application.claim.assess_claim import AssessClaim, AssessClaimResult, AuditStatus
from insurbank_ai.core.config import ChatProvider, get_settings
from insurbank_ai.infrastructure.llm.factory import build_claim_auditor
from insurbank_ai.infrastructure.llm.metrics import LlmMetrics
from tests.support.assessment import CATALOG, RulesOnlyRetriever, assessment_command, money
from tests.support.golden import CASES

pytestmark = pytest.mark.evals


def _row(case: dict[str, Any], result: AssessClaimResult, seconds: float) -> str:
    expected, got = case["expected"], result.assessment
    score = got.fraud.score if got.fraud else None
    marks = [
        "OK" if got.decision.value == expected["decision"] else "SAI",
        "OK" if got.approved_amount == money(expected["approved_amount"]) else "SAI",
        "OK" if score == expected["fraud_score"] else "SAI",
    ]
    return (
        f"| {case['case_id']} | {result.audit.status.value} | {expected['decision']} → {got.decision.value} "
        f"({marks[0]}) | {expected['approved_amount']} → {got.approved_amount} ({marks[1]}) "
        f"| {expected['fraud_score']} → {score} ({marks[2]}) | {seconds:.0f} s | {result.audit.model} |"
    )


async def test_llm_always_returns_a_usable_proposal_on_golden_cases() -> None:
    settings = get_settings()
    if settings.chat_provider is ChatProvider.FAKE:
        pytest.skip("Đặt CHAT_PROVIDER=ollama hoặc gemini để chạy với LLM thật")

    rows: list[str] = []
    unusable: list[tuple[str, str, str | None]] = []
    async with httpx.AsyncClient(base_url=settings.ollama_base_url) as client:
        auditor = build_claim_auditor(settings, client, LlmMetrics(CollectorRegistry()))
        await auditor.check_ready()
        use_case = AssessClaim(
            RulesOnlyRetriever(), auditor, CATALOG, audit_timeout=settings.claim_audit_timeout_seconds
        )
        for case in CASES:
            started = time.perf_counter()
            result = await use_case.execute(assessment_command(case))
            rows.append(_row(case, result, time.perf_counter() - started))
            if result.audit.status in (AuditStatus.UNAVAILABLE, AuditStatus.REJECTED):
                unusable.append((case["case_id"], result.audit.status.value, result.audit.problem))

    print("\n| Ca | LLM | Quyết định | Duyệt | Điểm | Thời gian | Model |\n|---|---|---|---|---|---|---|")
    print("\n".join(rows))
    for case_id, status, problem in unusable:
        print(f"{case_id}: {status} {problem}")
    assert unusable == []
