# AI Intelligent Service: ghi chú cho Claude

Đọc kèm `CLAUDE.md` gốc. Thiết kế: ADR-0009, 0010, `docs/claim-mock-data.md`. Phần lớn code viết ở Tuần 5-8.

## Quy ước Python

- Python 3.12, quản lý bằng `uv` (`uv sync`, `uv run ...`). Thêm dependency bằng `uv add`, commit cả `uv.lock`.
- `ruff` (line 110) + `mypy --strict` phải sạch. Type hint đầy đủ, không `Any` nếu tránh được.
- Hexagonal: `domain/` là dataclass thuần (`@dataclass(frozen=True)`), không import FastAPI/Pydantic/LangChain/SQLAlchemy. Port là `typing.Protocol` trong `application/ports/`. Pydantic chỉ ở biên (`api/v1`, structured output LLM, `core/config`).
- Tiền: `Decimal`, không `float`. Thời gian: `datetime` có tzinfo UTC.
- Async I/O (FastAPI, SQLAlchemy async, httpx). Không gọi blocking trong event loop.
- Log bằng `structlog`, có `correlation_id`; không log nội dung hóa đơn chưa che PII.

## LLM

- Mọi model nằm sau port: `VisionExtractorPort`, `ChatLLMPort`. Chọn bằng `VISION_PROVIDER` (`gemini` | `ollama` | `fake`). Test và CI luôn dùng `fake`.
- **Chỉ gửi dữ liệu trong `mock-data/`** lên Gemini free tier, luôn qua `infrastructure/pii/masking.py` trước.
- Prompt nằm trong `prompts/*.vN.md`, có version; đổi nội dung đáng kể thì tạo version mới, ghi version vào kết quả thẩm định.
- Văn bản tự do từ hóa đơn bọc trong `<untrusted_invoice_data>`; kết quả LLM luôn bị kiểm tra cứng bằng code (`approved_amount <= total_amount` và `<= hạn mức còn lại`).
- Fraud Score: `domain/fraud.py`, deterministic, mỗi tín hiệu có `code`, `weight`, `evidence`; LLM tối đa 10 điểm. Ngưỡng 30 (MANUAL_REVIEW) và 60 (SIU_REFERRAL).

## Test

- `tests/unit` chạy mặc định. `tests/integration` (marker `integration`, Testcontainers) và `tests/evals` (marker `evals`, đọc `mock-data/claims/golden_cases.json`, có thể gọi LLM thật) không chạy mặc định.
- Mỗi ca trong `golden_cases.json` là một test case kỳ vọng; đổi kết quả kỳ vọng phải giải thích trong PR.
