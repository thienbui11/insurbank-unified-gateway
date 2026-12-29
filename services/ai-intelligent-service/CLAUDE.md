# AI Intelligent Service: ghi chú cho Claude

Đọc kèm `CLAUDE.md` gốc. Thiết kế: ADR-0009, 0010, `docs/claim-mock-data.md`. Phần lớn code viết ở Tuần 5-8.

## Quy ước Python

- Python 3.12, quản lý bằng `uv` (`uv sync`, `uv run ...`). Thêm dependency bằng `uv add`, commit cả `uv.lock`.
- `ruff` (line 110) + `mypy --strict` phải sạch. Type hint đầy đủ, không `Any` nếu tránh được.
- Hexagonal: `domain/` là dataclass thuần (`@dataclass(frozen=True)`), không import FastAPI/Pydantic/LangChain/SQLAlchemy. Port là `typing.Protocol` trong `application/ports/`. Pydantic chỉ ở biên (`api/v1`, structured output LLM, `core/config`).
- Tiền: `Decimal`, không `float`. Thời gian: `datetime` có tzinfo UTC.
- Async I/O (FastAPI, SQLAlchemy async, httpx). Không gọi blocking trong event loop.
- `GET /v1/ocr/jobs/{jobId}` không trả số CCCD người mua (`_public_result` trong `api/v1/schemas.py`) và báo cáo thẩm định cũng không chứa (`application/claim/record.py`): Policy chuyển nguyên cả hai tới trình duyệt và lưu báo cáo lâu dài. Trường mới của hóa đơn mặc định bị che; chỉ thêm vào `_AS_PRINTED` khi bên gọi cần nguyên văn. Mã số thuế người bán, ký hiệu, số hóa đơn phải nguyên văn: Policy băm chúng để chống chi trùng (ADR-0017).
- Log bằng `structlog`, có `correlation_id`; không log nội dung hóa đơn chưa che PII.

## LLM

- Mọi model nằm sau port: `VisionExtractorPort`, `ChatLLMPort`. Chọn bằng `VISION_PROVIDER` và `CHAT_PROVIDER` (`gemini` | `ollama` | `fake`). Test và CI luôn dùng `fake`.
- Chat đi cùng chuỗi dự phòng như vision (`FallbackChatLLM`): Gemini chỉ khi `ChatRequest.data_class` là `SYNTHETIC`, và `GeminiChatLLM` tự kiểm lại. Kiểm model Ollama (thinking, digest ghim) dùng chung `ollama_model.OllamaModelGuard`.
- **Chỉ dữ liệu giả lập được lên Gemini free tier** (ADR-0016). Văn bản luôn qua `domain/pii/masking.py`. Ảnh không che PII được, nên thay bằng **cổng nhãn**: chỉ PNG có chunk tEXt `data_class=SYNTHETIC` mới được gửi Gemini, ảnh khác chỉ đọc bằng Ollama local.
  - Cổng có hai lớp có chủ ý: `FallbackVisionExtractor` định tuyến theo nhãn, và `GeminiVisionExtractor` tự kiểm lại nhãn trên chính byte sắp gửi. Không bao giờ dựng Gemini trần ngoài chuỗi dự phòng; runtime chỉ dựng extractor qua `infrastructure/llm/factory.py` (`fake` chỉ dựng trong lifespan cho test/dev).
  - Nhãn ai cũng giả được: cổng chống gửi nhầm, không chống người cố tình.
- **Đo lời gọi model** (`infrastructure/llm/metered.py`, `metrics.py`): `factory.py` bọc từng adapter trước khi đưa vào chuỗi dự phòng, `metrics` là tham số bắt buộc. Lớp bọc phải chuyển tiếp `check_ready()`, nếu không bước kiểm model lúc khởi động bị bỏ qua mà không ai báo. Lời gọi bị hủy vì quá `CLAIM_AUDIT_TIMEOUT_SECONDS` là `CancelledError`, không phải `Exception`, và được đếm là `cancelled`.
- Tên số liệu `ai_*` và giá trị nhãn là hợp đồng với `infra/observability` (ADR-0018): đổi thì sửa dashboard cùng PR. Nhãn chỉ nhận giá trị từ tập đóng, không có tên model, mã job hay nội dung hóa đơn. `domain/`, `application/` không import `prometheus_client`; số token đi ra qua trường `usage` của port.
- Prompt nằm trong `prompts/*.vN.md`, có version; đổi nội dung đáng kể thì tạo version mới, ghi version vào kết quả thẩm định.
- Văn bản tự do từ hóa đơn bọc trong `<untrusted_invoice_data>`; kết quả LLM luôn bị kiểm tra cứng bằng code (`approved_amount <= total_amount` và `<= hạn mức còn lại`).
- Fraud Score: `domain/fraud.py`, deterministic, mỗi tín hiệu có `code`, `weight`, `evidence`; LLM tối đa 10 điểm. Ngưỡng 30 (MANUAL_REVIEW) và 60 (SIU_REFERRAL).

## OCR bất đồng bộ (thiết kế OCR 5.7-5.8, ADR-0016)

- **Job:** bảng `ocr_job` trong `ai_db`. Nhận job = một câu `UPDATE ... (SELECT ... FOR UPDATE SKIP LOCKED LIMIT 1)` với `lease_token` mới; gọi model **ngoài** mọi transaction; ghi kết quả `WHERE id = ? AND lease_token = ?`. Ghi trả `False` nghĩa là đã mất hạn giữ: bỏ kết quả, log WARN. Chống job trùng bằng partial unique index `uq_ocr_job_active_image`, không bằng "đọc rồi chèn".
- **Hạn giữ** (`main.ocr_lease`) phải lớn hơn `GEMINI_TIMEOUT_SECONDS + OLLAMA_TIMEOUT_SECONDS`; đổi timeout thì hạn giữ tự đổi theo. Thử lại khi mọi model không trả lời: 30 s rồi 2 phút, tối đa 3 lần nhận. `ExtractionUnparseable` không thử lại. Lỗi không lường trước cũng được thử lại, nhưng lần nhận cuối ghi `PROCESSING_ERROR`, không phải `EXTRACTORS_UNAVAILABLE`.
- **Worker** (`infrastructure/ocr_worker.py`) chạy trong lifespan: `OCR_WORKER_CONCURRENCY` vòng `run_once`, cộng một vòng bảo trì (`expire_exhausted` mỗi phút, `purge` mỗi giờ). Lỗi chỉ log loại lỗi, vòng lặp không được chết; `stop()` chờ job đang chạy.
- **`result` JSONB** là cây JSON thuần; tiền là chuỗi thập phân không cố định số lẻ (`"16300000"`, `"1000.5"`), khớp `^\d{1,17}(\.\d{1,2})?$`. Số tiền ngoài pattern → job `FAILED` / `EXTRACTION_UNPARSEABLE`.
- **API** (`api/v1`): chủ sở hữu là cặp (`azp` hoặc `sub`, `sub`) lấy từ JWT đã kiểm (JWKS của `JWT_ISSUER_URI`, `iss`, `exp`), không đọc danh tính từ header client. Job của chủ khác trả 404 như job không tồn tại. Mọi lỗi là RFC 9457 `application/problem+json`, `type` = `https://insurbank.dev/problems/<code>`. Sửa endpoint thì sửa `contracts/openapi/ai-service.yaml` cùng PR.
- **Log:** `logging` chuẩn, định dạng JSON bằng structlog (`core/logging.py`), `correlation_id` từ `X-Correlation-Id` nằm trong contextvars. Không log ảnh, nội dung hóa đơn, `raw_output`, token hay message của exception (có thể chứa tham số SQL): chỉ log loại lỗi và id job.

## Thẩm định bồi thường (thiết kế tuần 8, mục 12)

- `POST /v1/claims/assess` **đồng bộ** (Thien chọn 16/12/2026): LLM có trần `CLAIM_AUDIT_TIMEOUT_SECONDS`, quá trần thì `MANUAL_REVIEW`. `Idempotency-Key` bắt buộc; `request_hash` tính trên body đã chuẩn hóa (`claim_schemas.py`).
- Hóa đơn, findings, độ tin cậy và `data_class` lấy từ job OCR của cùng chủ sở hữu, **không bao giờ** nhận từ client.
- Không gọi LLM trong transaction: đọc job → tra điều khoản → LLM → `INSERT`, mỗi bước một transaction ngắn. Chống trùng bằng unique `uq_claim_assessments_idempotency`.
- `claim_assessments.result` là cây JSON của `application/claim/record.py` (tiền là chuỗi); đổi hình dạng thì sửa `ClaimAssessmentOut` và OpenAPI cùng PR.
- `CHAT_PROVIDER=fake` dùng `UnavailableClaimAuditor`: không có nhánh nào tự chấp nhận đề xuất giả.

## Tra cứu điều khoản (thiết kế tuần 8, mục 13)

- `CLAUSE_RETRIEVAL=lexical|hybrid`; mặc định trong code là `lexical` để test/CI không cần model. `hybrid` = mã điều khoản khớp nguyên văn đứng đầu, rồi full-text và vector trộn RRF (`application/policy/hybrid_retrieval.py`).
- Embedding chỉ qua Ollama local (`bge-m3`, 1024 chiều), không bao giờ Gemini. Vector lưu ở `clause_embeddings` theo `(chunk_id, model)`; tính bằng `python -m insurbank_ai.embed_clauses`. Đổi model khác số chiều cần migration mới.
- Mọi truy vấn lọc cứng `product_version` (và `model` với vector) trong `WHERE`. Embedding lỗi khi tra thì câu hỏi đó về từ vựng, không làm hỏng thẩm định.
- Không thêm chỉ mục ANN khi corpus còn nhỏ: quét tuần tự là chính xác. Đổi k của RRF, số ứng viên hay văn bản embedding thì đo lại bằng `evals.rag` và cập nhật `docs/evals/2026-12-clause-retrieval-week8.md`; không sửa `questions.json` theo kết quả.

## Alembic (`ai_db`)

- Schema do Alembic quản lý (`alembic/versions/`), migration viết tay, không autogenerate: CHECK và partial unique index phải hiện rõ.
- Migration đã có trên `main` là bất biến: muốn đổi thì thêm version mới. `uv run alembic upgrade head` trước khi chạy service; `DATABASE_URL` ghi đè cấu hình.
- Bảng Core trong `ocr_job_repository.py` chỉ là bản sao kiểu cột; nguồn sự thật là migration. Test `integration` migrate từ DB trống lên mới nhất.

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
