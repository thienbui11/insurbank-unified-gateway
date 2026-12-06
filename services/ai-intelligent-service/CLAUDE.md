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
- Marker `render` (Playwright Chromium thật) không chạy mặc định: `uv run --group datagen pytest -m render`.

## Bộ sinh dữ liệu OCR (`evals/datagen`, ADR-0015)

- Công cụ đo, nằm ngoài wheel và image Docker; phụ thuộc thêm ở nhóm uv `datagen`. mypy: `uv run --group datagen mypy src evals`.
- **Quy tắc import:** chỉ `render_png.py` import `playwright`, chỉ `degrade.py` import `PIL`/`numpy`; module khác chỉ dùng thư viện chuẩn, `jinja2` và `insurbank_ai.domain`, để unit test chạy với nhóm `dev`. Test cần Pillow/Playwright import bên trong hàm.
- 12 đặc tả golden (`mock-data/claims/invoices/*.json`) do `golden.py` sinh: sửa script rồi `uv run python -m evals.datagen.golden`, không sửa tay JSON.
- Nhãn (`expected_findings`) tra từ bảng `EXPECTED_FINDINGS`, không gọi `validate()` để gán nhãn.
- Không commit `mock-data/claims/generated/`.

## Bộ đánh giá OCR (`evals/ocr`, ADR-0015)

- Chấm: `uv run python -m evals.ocr run --dataset <thư mục build> --extractor fake:<HỒ SƠ>`. Báo cáo ghi vào `<dataset>/reports/`, **không commit** (tuần 5); commit báo cáo model thật hay không quyết ở tuần 6.
- Định nghĩa metric (FP, lọt qua, chưa có bộ phát hiện) ở `evals/README.md`. Câu cảnh báo 6.4 chỉ định nghĩa ở `evals/ocr/report.py` (`SYNTHETIC_WARNING`).
- `src/` không import `evals`: `FakeVisionExtractor` nhận bảng `sha256 → đáp án` do bên gọi dựng.
- Tiêu chí 6.1 là test mặc định `tests/unit/ocr_eval/test_week5_targets.py`; đổi ngưỡng phải giải thích trong PR.
