"""Hiện thực `ClaimAuditPort` bằng `ChatLLMPort` và prompt `claim_audit` (thiết kế tuần 8, mục 7).

Bốn việc adapter làm, theo thứ tự:
1. **Che PII** mọi chuỗi lấy từ hóa đơn (chẩn đoán, ghi chú, mô tả dòng, đơn vị) bằng `mask_pii`.
2. **Bọc dữ liệu hóa đơn** trong `<untrusted_invoice_data>` dưới dạng JSON, với `<` và `>` thoát thành
   `\\u003c`/`\\u003e`: văn bản trên hóa đơn không thể tự đóng thẻ hay mở thẻ giả. JSON vẫn hợp lệ và
   model vẫn đọc được nội dung.
3. **Ràng buộc đầu ra bằng schema dựng theo từng hồ sơ**: số dòng đúng bằng số dòng hóa đơn, mã danh mục
   và điều khoản loại trừ chỉ trong danh sách đóng, điểm 0..10, không có trường số tiền nào. Ollama ép
   theo schema khi sinh; Gemini cũng vậy. Domain vẫn hậu kiểm lại (`accept_proposal`), vì schema là ràng
   buộc của model chứ không phải bảo đảm của ta.
4. **Đổi lỗi** sang `AuditUnavailableError` không chứa nội dung hóa đơn hay đầu ra.

Giá tham chiếu của danh mục **không** gửi đi: LLM chỉ cần mã và mô tả để phân loại, còn so giá là việc
của code (tín hiệu `PRICE_INFLATION`).
"""

import json
from decimal import Decimal
from typing import Any, Final

from pydantic import BaseModel, ValidationError

from insurbank_ai.application.ports.chat import (
    ChatLLMPort,
    ChatOutputError,
    ChatRequest,
    ChatUnavailableError,
)
from insurbank_ai.application.ports.claim_audit import (
    AuditContext,
    AuditResponse,
    AuditUnavailableError,
)
from insurbank_ai.domain.claim.proposal import AuditProposal, LineProposal
from insurbank_ai.domain.fraud import LLM_MAX_POINTS
from insurbank_ai.infrastructure.llm.fallback import ReadinessCheck
from insurbank_ai.infrastructure.llm.prompts import Prompt
from insurbank_ai.infrastructure.pii.masking import mask_pii

UNTRUSTED_TAG: Final = "untrusted_invoice_data"
REASON_MAX_CHARS: Final = 120
NARRATIVE_REASON_MAX_CHARS: Final = 240


class _LineOut(BaseModel):
    index: int
    reason: str = ""
    item_code: str | None = None
    exclusion_clause_id: str | None = None


class _AuditOut(BaseModel):
    """Model parse rộng hơn schema gửi đi: điểm ngoài [0, 10] vẫn đọc được để domain loại cả gói."""

    lines: list[_LineOut]
    narrative_reason: str = ""
    narrative_points: int = 0


def audit_response_schema(context: AuditContext) -> dict[str, Any]:
    """JSON Schema của đầu ra cho đúng hồ sơ này. Thứ tự khóa đặt lý do trước lựa chọn."""
    count = len(context.lines)
    codes = list(dict.fromkeys(item.code for item in context.catalog))
    return {
        "type": "object",
        "properties": {
            "lines": {
                "type": "array",
                "minItems": count,
                "maxItems": count,
                "items": {
                    "type": "object",
                    "properties": {
                        "index": {"type": "integer", "minimum": 0, "maximum": max(count - 1, 0)},
                        "reason": {"type": "string", "maxLength": REASON_MAX_CHARS},
                        "item_code": _choice(codes),
                        "exclusion_clause_id": _choice(list(context.exclusion_clause_ids)),
                    },
                    "required": ["index", "reason", "item_code", "exclusion_clause_id"],
                },
            },
            "narrative_reason": {"type": "string", "maxLength": NARRATIVE_REASON_MAX_CHARS},
            "narrative_points": {"type": "integer", "minimum": 0, "maximum": LLM_MAX_POINTS},
        },
        "required": ["lines", "narrative_reason", "narrative_points"],
    }


def _choice(values: list[str]) -> dict[str, Any]:
    if not values:
        return {"type": "null"}
    return {"anyOf": [{"type": "string", "enum": values}, {"type": "null"}]}


def _masked(value: str | None) -> str | None:
    return mask_pii(value) if value else value


def _number(value: Decimal | None) -> str | None:
    return None if value is None else str(value)


def _untrusted_json(context: AuditContext) -> str:
    data = {
        "line_of_business": context.line_of_business.value,
        "diagnosis_or_damage": _masked(context.diagnosis_or_damage),
        "free_text_notes": _masked(context.free_text_notes),
        "lines": [
            {
                "index": line.index,
                "description": _masked(line.description),
                "printed_item_code": line.item_code or None,
                "unit": _masked(line.unit),
                "quantity": _number(line.quantity),
                "unit_price": _number(line.unit_price),
            }
            for line in context.lines
        ],
    }
    # `<` và `>` chỉ có thể nằm trong chuỗi JSON, nên thoát chúng không đổi cấu trúc.
    return _escape_angles(json.dumps(data, ensure_ascii=False, indent=1))


def _escape_angles(text: str) -> str:
    return text.replace("<", "\\u003c").replace(">", "\\u003e")


def build_user_message(context: AuditContext) -> str:
    clauses = "\n\n".join(f"[{c.clause_id}] {c.title}\n{c.text}" for c in context.clauses)
    catalog = "\n".join(f"{i.code}: {i.description} (đơn vị: {i.unit})" for i in context.catalog)
    exclusions = ", ".join(context.exclusion_clause_ids)
    vehicle = (
        f"<insured_vehicle>\n{_escape_angles(context.insured_vehicle)}\n</insured_vehicle>\n\n"
        if context.insured_vehicle
        else ""
    )
    return (
        f"Phiên bản quy tắc: {context.product_version}\n\n"
        f"<policy_clauses>\n{clauses}\n</policy_clauses>\n\n"
        f"<allowed_item_codes>\n{catalog}\n</allowed_item_codes>\n\n"
        f"<allowed_exclusion_clauses>\n{exclusions}\n</allowed_exclusion_clauses>\n\n"
        f"{vehicle}<{UNTRUSTED_TAG}>\n{_untrusted_json(context)}\n</{UNTRUSTED_TAG}>"
    )


class LlmClaimAuditor:
    def __init__(self, chat: ChatLLMPort, prompt: Prompt) -> None:
        self._chat = chat
        self._prompt = prompt
        self._prompt_version = f"{prompt.name}.{prompt.version}"

    async def check_ready(self) -> None:
        """Gọi khi khởi động: kiểm model chat nếu nó có bước kiểm (Ollama chặn model thinking, sai digest)."""
        if isinstance(self._chat, ReadinessCheck):
            await self._chat.check_ready()

    async def propose(self, context: AuditContext) -> AuditResponse:
        request = ChatRequest(
            system=self._prompt.text,
            user=build_user_message(context),
            response_schema=audit_response_schema(context),
            data_class=context.data_class,
        )
        try:
            completion = await self._chat.complete_json(request)
        except ChatUnavailableError as exc:
            raise AuditUnavailableError(
                f"LLM không khả dụng ({exc.reason})", prompt_version=self._prompt_version
            ) from None
        except ChatOutputError as exc:
            raise AuditUnavailableError(
                f"Đầu ra LLM không dùng được: {exc}", prompt_version=self._prompt_version
            ) from None

        model = f"{completion.provider}/{completion.model}"
        if completion.model_digest:
            model = f"{model}@{completion.model_digest[:12]}"
        try:
            parsed = _AuditOut.model_validate_json(completion.text)
        except ValidationError:
            raise AuditUnavailableError(
                "Đầu ra LLM không khớp schema thẩm định", model=model, prompt_version=self._prompt_version
            ) from None
        proposal = AuditProposal(
            lines=tuple(
                LineProposal(line.index, line.item_code, line.exclusion_clause_id, line.reason)
                for line in parsed.lines
            ),
            narrative_points=parsed.narrative_points,
            narrative_reason=parsed.narrative_reason,
        )
        return AuditResponse(proposal=proposal, model=model, prompt_version=self._prompt_version)
