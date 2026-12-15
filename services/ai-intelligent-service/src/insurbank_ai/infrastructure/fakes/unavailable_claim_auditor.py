"""Bộ thẩm định dùng khi `CHAT_PROVIDER=fake`: luôn báo LLM không dùng được.

Hồ sơ vẫn được tính Fraud Score phần quy tắc, nhưng mọi hồ sơ cần LLM đều sang người duyệt
(`MANUAL_REVIEW` / `AUDIT_UNAVAILABLE`, không có số tiền đề xuất). Không có nhánh nào tự chấp nhận một đề
xuất giả, nên cấu hình test/dev không bao giờ sinh ra số tiền "được duyệt".
"""

from typing import Final

from insurbank_ai.application.ports.claim_audit import AuditContext, AuditResponse, AuditUnavailableError

FAKE_MODEL: Final = "fake/unavailable"


class UnavailableClaimAuditor:
    async def propose(self, context: AuditContext) -> AuditResponse:
        raise AuditUnavailableError("CHAT_PROVIDER=fake, không gọi LLM", model=FAKE_MODEL)
