# Kế hoạch triển khai: OCR hóa đơn bằng Vision LLM thật, chạy bất đồng bộ (tuần 6)

> **Cho agent thực thi:** BẮT BUỘC dùng sub-skill `superpowers:subagent-driven-development` (khuyên dùng) hoặc `superpowers:executing-plans` để làm từng task. Các bước dùng checkbox (`- [ ]`).

**Mục tiêu:** nối Gemini (chính) và Qwen3-VL qua Ollama (dự phòng) vào OCR hóa đơn, đo bằng bộ chấm điểm tuần 5, và mở endpoint OCR bất đồng bộ có `field_confidence` đo được.

**Kiến trúc:**

- Adapter `httpx` sau `VisionExtractorPort`, bọc trong `FallbackVisionExtractor` (dự phòng theo tính sẵn sàng, cổng nhãn `SYNTHETIC`).
- Kết quả đi qua `validate()`, tra cứu HĐĐT và bảng độ tin cậy dựng từ bộ chấm điểm.
- Job lưu trong `ai_db.ocr_job`; worker asyncio nhận job bằng `FOR UPDATE SKIP LOCKED` + `lease_token`, gọi model giữa hai transaction ngắn.

**Công nghệ:** Python 3.12, FastAPI, httpx, Pydantic v2 (chỉ ở biên), SQLAlchemy 2 async + asyncpg, Alembic, PyJWT, pytest + Testcontainers.

**Thiết kế (đã duyệt 10/12/2026):** [2026-12-10-ocr-vision-adapters-design.md](2026-12-10-ocr-vision-adapters-design.md). Kế hoạch này không lặp lại lý do; "mục X" là mục trong bản thiết kế. Thư mục làm việc: `services/ai-intelligent-service` (gọi tắt `svc/`), trừ khi ghi rõ.

## Ràng buộc chung

- Mỗi PR chỉ mở khi xanh: `uv run ruff check . && uv run ruff format --check . && uv run --group datagen mypy src evals && uv run pytest`. PR 5 thêm `uv run pytest -m integration`.
- `domain/` chỉ thư viện chuẩn (`tests/unit/domain/test_domain_purity.py` kiểm). Pydantic chỉ ở `api/`, `core/config`, `infrastructure/llm/invoice_schema.py`.
- Tiền `Decimal`; trong JSON của API là chuỗi khớp `^\d{1,17}(\.\d{1,2})?$`.
- Khóa UUIDv7 qua port `IdGenerator`; giờ qua `Clock` được inject; trạng thái `VARCHAR + CHECK`.
- Không log nội dung hóa đơn, ảnh, `raw_output`; log có `correlation_id`.
- Không gọi LLM hay HTTP ngoài trong transaction DB.
- Mặc định Ollama: `qwen3-vl:8b-instruct`, `temperature 0`, `num_ctx 16384`, `num_predict 2048`, `think: false`.
- Ảnh tối đa 5 MB (`5_242_880` byte), PNG hoặc JPEG.
- Job: tối đa 3 lần thử; backoff 30 s rồi 120 s; worker hỏi DB mỗi 2 s; đồng thời mặc định 1; dọn dữ liệu sau 7 ngày, chạy mỗi giờ.
- Bảng độ tin cậy: Laplace `(hits + 1) / (n + 2)`; ô `n < 20` dùng giá trị gộp của trường; ECE 10 khoảng chia đều.
- Test mặc định không Docker, không mạng, không LLM. LLM thật: marker `evals`. Postgres: marker `integration`.
- Commit Conventional Commits, kết thúc bằng dòng `Co-Authored-By` theo quy ước phiên làm việc. Không commit `.mcp.json`, `reports/`, `research_notes/`, `.claude/agents/`, `.claude/skills/*`.

## Trọng tâm review

Các tình huống thiết kế ngụ ý nhưng dễ lọt; test tương ứng đã thêm vào task sở hữu:

1. **Ảnh PNG có chunk tEXt `data_class` nhưng giá trị khác `SYNTHETIC`**, hoặc chunk nằm sau `IDAT`, hoặc PNG hỏng: phải là `UNMARKED`, không ném lỗi (Task 2).
2. **Model trả số tiền dạng chuỗi có dấu phân cách** (`"16.300.000"`) hoặc số thực (`16300000.0`): chuỗi hợp lệ được chuẩn hóa, số thực có phần lẻ khác 0 thì `ExtractionUnparseable` (Task 3).
3. **Gemini trả 200 nhưng `finishReason` là `MAX_TOKENS`, hoặc không có `candidates`:** JSON bị cắt là `ExtractionUnparseable`, không có candidate là `ExtractorUnavailable(BLOCKED)` (Task 5).
4. **Hai request POST cùng ảnh đến cùng lúc:** cùng một `jobId` (Task 14, integration).
5. **Worker chết sau khi model trả lời nhưng trước TX2:** job được nhận lại khi hết hạn giữ, không bị kẹt ở `PROCESSING` (Task 14, integration).

---

## PR 1: tài liệu quyết định (`docs/adr-0016-vision-ocr`)

### Task 1: ADR-0016, bất biến 8, commit thiết kế và kế hoạch

**Files:**

- Create: `docs/adr/0016-vision-ocr-fallback-and-async.md`
- Modify: `docs/adr/README.md` (thêm dòng 0016; dòng 0009 đổi trạng thái thành `Superseded by ADR-0016`), `CLAUDE.md` (bất biến 8)
- Add: `docs/plans/2026-12-10-ocr-vision-adapters-design.md`, `docs/plans/2026-12-10-ocr-vision-adapters-plan.md`

ADR-0009 là `Accepted` và **không được sửa** (quy ước `docs/adr/README.md`); chỉ bảng README đổi trạng thái.

- [ ] **Bước 1:** tạo nhánh từ `origin/main`: `git switch -c docs/adr-0016-vision-ocr origin/main`.
- [ ] **Bước 2:** viết ADR-0016 theo `0000-template.md`, trạng thái `Supersedes ADR-0009`, người quyết định Thien, ngày 2026-12-10. Nội dung lấy từ mục 6.3 của thiết kế, cộng thêm số liệu spike ở mục 1.1. Câu trả lời phỏng vấn:
  > Dự phòng chỉ để hệ thống luôn trả lời; độ đúng do bộ kiểm tra bằng code gác và độ tin cậy là tỷ lệ đúng đã đo, nên đổi model không đổi cách ta tin kết quả.
- [ ] **Bước 3:** `CLAUDE.md` gốc, bất biến 8 đổi thành: `**Chỉ dữ liệu giả lập** được gửi lên Gemini free tier: văn bản luôn qua \`pii/masking\`, ảnh phải mang nhãn PNG \`data_class=SYNTHETIC\` (ADR-0016). Không đưa dữ liệu thật vào repo.`
- [ ] **Bước 4:** commit `docs(adr): add ADR-0016 vision OCR fallback and async jobs`.

---

## PR 2: adapter Vision thật (`feat/ai-vision-adapters`)

### Task 2: port mở rộng, nhãn dữ liệu, cấu hình

**Files:**

- Modify: `svc/src/insurbank_ai/application/ports/vision.py`, `svc/src/insurbank_ai/core/config.py`, `.env.example` (gốc repo)
- Create: `svc/src/insurbank_ai/application/ocr/data_class.py`
- Test: `svc/tests/unit/application/test_data_class.py`, `svc/tests/unit/test_config.py`

**Interfaces (Produces):**

```python
# application/ports/vision.py
@dataclass(frozen=True)
class ExtractionResult:           # thêm hai trường, đều mặc định None
    ...
    model_digest: str | None = None
    fallback_reason: str | None = None

class UnavailableReason(StrEnum):
    RATE_LIMITED = "RATE_LIMITED"; SERVER_ERROR = "SERVER_ERROR"; TIMEOUT = "TIMEOUT"
    CONNECTION = "CONNECTION"; AUTH = "AUTH"; BLOCKED = "BLOCKED"; NOT_CONFIGURED = "NOT_CONFIGURED"

class ExtractorUnavailable(Exception):
    def __init__(self, reason: UnavailableReason, detail: str) -> None: ...
    reason: UnavailableReason

class ExtractionUnparseable(Exception):
    def __init__(self, detail: str, raw_output: str) -> None: ...
    raw_output: str

# application/ocr/data_class.py
class DataClass(StrEnum): SYNTHETIC = "SYNTHETIC"; UNMARKED = "UNMARKED"
def read_data_class(image: bytes) -> DataClass
```

`Settings` thêm (giá trị mặc định):

- `gemini_timeout_seconds: float = 60`, `gemini_thinking: bool = False` (đổi sau khi đo ở Task 12);
- `ollama_vision_model = "qwen3-vl:8b-instruct"`, `ollama_vision_digest: str | None = None`, `ollama_timeout_seconds: float = 120`, `ollama_num_predict: int = 2048`;
- `prompts_dir: Path = Path("prompts")`, `einvoice_registry_path: Path | None = None`, `confidence_dir: Path | None = None` (None = thư mục resource đóng gói);
- `ocr_worker_concurrency: int = 1`, `ocr_max_image_bytes: int = 5_242_880`, `ocr_result_retention_days: int = 7`;
- `jwt_issuer_uri: str = "http://localhost:9000/realms/insurbank"`.

- [ ] **Bước 1: viết test hỏng** `test_data_class.py`. Dựng PNG bằng tay với `zlib` + `struct`, không cần Pillow: helper `_png(chunks: list[tuple[bytes, bytes]]) -> bytes` trong file test.
  - `test_png_with_synthetic_text_chunk_is_synthetic`: tEXt `data_class\0SYNTHETIC` trước IDAT → `SYNTHETIC`.
  - `test_png_with_other_value_is_unmarked` (`data_class\0REAL`).
  - `test_text_chunk_after_idat_is_still_read`: tEXt sau IDAT vẫn đọc (Pillow có thể ghi ở đó; đọc đến `IEND`).
  - `test_jpeg_and_garbage_and_truncated_png_are_unmarked`: `b"\xff\xd8..."`, `b""`, PNG cắt giữa chunk → `UNMARKED`, không ném lỗi.
  - `test_real_datagen_png_is_synthetic`: marker `render`, đọc một PNG do `evals.datagen.degrade` sinh.
- [ ] **Bước 2:** `uv run pytest tests/unit/application/test_data_class.py -v` → FAIL (`ModuleNotFoundError`).
- [ ] **Bước 3:** hiện thực `read_data_class` bằng `struct` duyệt chunk (độ dài 4 byte big-endian, kiểu 4 byte, dữ liệu, CRC) tới `IEND`; mọi lỗi cấu trúc trả `UNMARKED`. Mở rộng port và `Settings` như Interfaces. `.env.example`: `OLLAMA_VISION_MODEL=qwen3-vl:8b-instruct`, thêm `OLLAMA_VISION_DIGEST=` và các biến mới (mục 5.10), không có giá trị bí mật.
- [ ] **Bước 4:** `test_config.py::test_defaults_match_design` kiểm các giá trị mặc định trên. Chạy `uv run pytest tests/unit -v` → PASS (test cũ của `ExtractionResult` vẫn xanh vì trường mới có mặc định).
- [ ] **Bước 5:** commit `feat(ai): add vision error types, synthetic data-class reader and settings`.

### Task 3: codec, model biên, prompt v1

**Files:**

- Create: `svc/src/insurbank_ai/application/ocr/codec.py` (chuyển `invoice_to_dict`, `invoice_from_dict`, `_line_from_dict`, `_json_value` từ `evals/datagen/spec.py`; `spec.py` import lại từ đây, không đổi byte JSON golden)
- Create: `svc/src/insurbank_ai/infrastructure/llm/invoice_schema.py`, `svc/src/insurbank_ai/infrastructure/llm/prompts.py`
- Modify: `svc/prompts/ocr_invoice.v1.md`
- Test: `svc/tests/unit/infrastructure/llm/test_invoice_schema.py`, `svc/tests/unit/infrastructure/llm/test_prompts.py`

**Interfaces (Produces):**

```python
# application/ocr/codec.py
def invoice_to_dict(invoice: InvoiceExtraction) -> dict[str, object]
def invoice_from_dict(data: Mapping[str, Any]) -> InvoiceExtraction

# infrastructure/llm/invoice_schema.py
def response_json_schema() -> dict[str, object]          # JSON Schema cho structured output
def parse_extraction(raw: str, invoice_type: InvoiceType) -> InvoiceExtraction
    # ném ExtractionUnparseable(detail, raw) khi JSON hỏng, sai kiểu, tiền/ngày không chuẩn hóa được

# infrastructure/llm/prompts.py
@dataclass(frozen=True)
class Prompt: name: str; version: str; text: str
def load_prompt(prompts_dir: Path, name: str = "ocr_invoice") -> Prompt
    # chọn file `<name>.v<N>.md` có N lớn nhất và front matter `status: active`
```

- [ ] **Bước 1: test hỏng** `test_invoice_schema.py`:
  - `test_parses_spike_output_for_golden_h1`: chuỗi JSON đúng như model trả (copy một đầu ra 8b-instruct từ spike, đã là dữ liệu giả lập) → `total_amount == Decimal("21838000")`, `issue_date == date(2026, 10, 5)`.
  - `test_money_with_thousand_separators_is_normalized`: `"16.300.000"` → `Decimal("16300000")`.
  - `test_float_with_fraction_is_unparseable`: `16300000.5` → `ExtractionUnparseable`.
  - `test_truncated_json_is_unparseable_and_keeps_raw`: `exc.raw_output == raw`.
  - `test_invalid_date_is_unparseable` (`"2026-13-01"`).
  - `test_missing_fields_become_none` và `test_invoice_type_comes_from_argument_not_model`.
  - `test_schema_has_no_field_confidence_and_lists_schema2_fields`.
- [ ] **Bước 2: test hỏng** `test_prompts.py`:
  - `test_loads_active_v1_and_reads_version`: `version == "v1"`.
  - `test_prompt_covers_spike_rules`: văn bản chứa các cụm `"null"`, `"Ký hiệu"`, `"Số"`, `"nguyên văn"`, `"plate_number"`, `"free_text_notes"` (mục 5.4).
- [ ] **Bước 3:** chạy hai file test → FAIL.
- [ ] **Bước 4:** chuyển codec, viết model Pydantic biên (mọi trường optional; tiền nhận `int | str`; dòng hàng có `vat_rate`). Chuẩn hóa tiền bằng `domain.invoice.amounts.parse_vnd`. Viết nội dung `ocr_invoice.v1.md`: front matter `version: v1`, `status: active`; bảy yêu cầu ở mục 5.4; ví dụ ký hiệu `1C26TAA` tách khỏi số `00012873`.
- [ ] **Bước 5:** `uv run pytest tests/unit -v` → PASS, gồm `tests/unit/datagen` (golden JSON không đổi byte).
- [ ] **Bước 6:** commit `feat(ai): add invoice boundary schema, codec and OCR prompt v1`.

### Task 4: adapter Ollama

**Files:**

- Create: `svc/src/insurbank_ai/infrastructure/llm/ollama_vision.py`
- Test: `svc/tests/unit/infrastructure/llm/test_ollama_vision.py`

**Interfaces:**

- Consumes: `Prompt`, `parse_extraction`, `response_json_schema`, các lỗi ở Task 2.
- Produces:

```python
class OllamaVisionExtractor:              # hiện thực VisionExtractorPort
    def __init__(self, client: httpx.AsyncClient, *, model: str, digest: str | None,
                 prompt: Prompt, timeout: float, num_predict: int) -> None
    async def check_ready(self) -> None    # gọi khi khởi động
    @property
    def ready(self) -> bool
    @property
    def extractor_id(self) -> str          # "ollama"
    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult
class OllamaModelRejected(RuntimeError)   # model thinking hoặc sai digest: không cho khởi động
```

- [ ] **Bước 1: test hỏng**, dùng `httpx.MockTransport`:
  - `test_check_ready_rejects_thinking_model`: `/api/show` trả `capabilities: ["completion","vision","thinking"]` → `OllamaModelRejected`.
  - `test_check_ready_rejects_digest_mismatch`.
  - `test_check_ready_marks_not_ready_when_model_missing`: 404 → `ready is False`, không ném; `extract` sau đó ném `ExtractorUnavailable(NOT_CONFIGURED)`.
  - `test_request_body_pins_options`: body `/api/chat` có `model`, `think: False`, `format` là schema, `options` là `temperature 0`, `num_ctx 16384`, `num_predict 2048`, ảnh base64.
  - `test_maps_errors`: 500 → `SERVER_ERROR`; `httpx.ReadTimeout` → `TIMEOUT`; `httpx.ConnectError` → `CONNECTION`.
  - `test_done_reason_length_is_unparseable`: `done_reason: "length"` → `ExtractionUnparseable`.
  - `test_result_records_model_digest_and_prompt_version`.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực. Digest lấy từ `/api/show` hoặc `/api/tags`; so với `digest` khi cấu hình có giá trị.
- [ ] **Bước 4:** chạy → PASS.
- [ ] **Bước 5:** commit `feat(ai): add Ollama vision extractor with thinking and digest guards`.

### Task 5: adapter Gemini

**Files:**

- Create: `svc/src/insurbank_ai/infrastructure/llm/gemini_vision.py`
- Test: `svc/tests/unit/infrastructure/llm/test_gemini_vision.py`

**Interfaces (Produces):**

```python
class GeminiVisionExtractor:              # hiện thực VisionExtractorPort
    def __init__(self, client: httpx.AsyncClient, *, api_key: SecretStr | None, model: str,
                 prompt: Prompt, timeout: float, thinking: bool) -> None
    @property
    def extractor_id(self) -> str          # "gemini"
    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult
class NotSyntheticImageError(RuntimeError)  # lỗi lập trình: ảnh không nhãn tới được adapter
```

Trước khi viết, tra Context7 hoặc tài liệu chính thức của Gemini API (REST `generateContent`): structured output theo JSON Schema, cách tắt thinking, cấu trúc `candidates`/`finishReason`/`promptFeedback`. Ghi URL tài liệu vào docstring module.

- [ ] **Bước 1: test hỏng** (`MockTransport`):
  - `test_unmarked_image_never_sent`: ảnh `UNMARKED` → `NotSyntheticImageError`, transport nhận **0** request.
  - `test_missing_api_key_is_not_configured`: → `ExtractorUnavailable(NOT_CONFIGURED)`, 0 request.
  - `test_maps_http_errors`: 429 → `RATE_LIMITED`; 503 → `SERVER_ERROR`; 401 và 403 → `AUTH`; timeout → `TIMEOUT`.
  - `test_blocked_or_empty_candidates_is_blocked`: `promptFeedback.blockReason`, `finishReason: "SAFETY"`, hoặc không có `candidates` → `BLOCKED`.
  - `test_max_tokens_is_unparseable`: `finishReason: "MAX_TOKENS"` với JSON dở dang.
  - `test_http_400_is_unparseable_not_fallback`: → `ExtractionUnparseable`.
  - `test_api_key_never_appears_in_exception_text`.
  - `test_request_uses_schema_and_temperature_zero`.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực; kiểm `read_data_class(image)` trước mọi thứ khác. Key gửi qua header, không qua query string.
- [ ] **Bước 4:** chạy → PASS.
- [ ] **Bước 5:** commit `feat(ai): add Gemini vision extractor with synthetic-only guard`.

### Task 6: chuỗi dự phòng và nối dây

**Files:**

- Create: `svc/src/insurbank_ai/infrastructure/llm/fallback.py`, `svc/src/insurbank_ai/infrastructure/llm/factory.py`
- Test: `svc/tests/unit/infrastructure/llm/test_fallback.py`

**Interfaces (Produces):**

```python
class FallbackVisionExtractor:            # hiện thực VisionExtractorPort
    def __init__(self, primary: VisionExtractorPort | None, local: VisionExtractorPort) -> None
    async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult
def build_vision_extractor(settings: Settings, client: httpx.AsyncClient) -> VisionExtractorPort
    # gemini → FallbackVisionExtractor(Gemini, Ollama); ollama → FallbackVisionExtractor(None, Ollama); fake → lỗi (fake chỉ dựng trong test)
```

`fallback_reason`: `NOT_SYNTHETIC`, `GEMINI_RATE_LIMITED`, `GEMINI_UNAVAILABLE` (SERVER_ERROR, TIMEOUT, CONNECTION, NOT_CONFIGURED), `GEMINI_AUTH`, `GEMINI_BLOCKED`.

- [ ] **Bước 1: test hỏng** với extractor giả lập lỗi:
  - `test_synthetic_uses_primary_when_it_answers`: `fallback_reason is None`.
  - `test_each_unavailable_reason_falls_back_with_reason` (parametrize 7 lý do → mã ở trên).
  - `test_unparseable_from_primary_does_not_fall_back`: ném lại `ExtractionUnparseable`, local được gọi 0 lần.
  - `test_unmarked_goes_local_only_even_when_local_fails`: primary được gọi 0 lần; local ném `ExtractorUnavailable` thì ném lại, primary vẫn 0 lần.
  - `test_without_primary_synthetic_goes_local_with_no_reason`.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực; `factory.py` dựng adapter từ `Settings`, nạp prompt một lần.
- [ ] **Bước 4:** chạy → PASS.
- [ ] **Bước 5:** commit `feat(ai): add availability-based vision fallback`.

### Task 7: bộ chấm điểm gọi model thật, dọn dependency

**Files:**

- Modify: `svc/evals/ocr/__main__.py`, `svc/evals/ocr/runner.py`, `svc/pyproject.toml`, `svc/uv.lock`, `svc/evals/README.md`
- Create: `svc/tests/evals/test_real_extractors.py`
- Test: `svc/tests/unit/ocr_eval/test_runner_and_report.py`

**Interfaces:**

- Consumes: `GeminiVisionExtractor`, `OllamaVisionExtractor` (dùng trực tiếp, **không** qua `FallbackVisionExtractor`).
- Produces:
  - `run(dataset, extractor, extractor_id, *, rate_limit_retries: int = 0) -> RunResult`: gặp `ExtractorUnavailable(RATE_LIMITED)` thì chờ 30 s × lần thử rồi gọi lại, tối đa `rate_limit_retries` lần.
  - `DocumentOutcome` thêm `raw_output: str | None = None`.
  - `write_report` ghi thêm `extractions.jsonl`: mỗi dòng có `doc_id`, `extraction` (qua `invoice_to_dict`) hoặc `null`, `error`, `raw_output`, `model`, `model_digest`, `prompt_version`.
  - CLI `--extractor` nhận `gemini`, `ollama`, `fake:<HỒ SƠ>`; thêm `--limit N`.

Các bước:

- [ ] **Bước 1: test hỏng.**
  - `test_rate_limited_document_is_retried_then_recorded`: extractor giả ném `RATE_LIMITED` một lần rồi trả kết quả; `asyncio.sleep` được patch.
  - `test_extractions_jsonl_round_trips`.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực.
  - Gỡ `langchain-google-genai` và `langchain-ollama` bằng `uv remove` nếu `grep -r langchain src evals` không còn chỗ dùng; giữ `langchain-core`.
  - Viết `tests/evals/test_real_extractors.py` (marker `evals`): chạy golden 12 với extractor chọn qua `VISION_PROVIDER`, chỉ assert không có lỗi extractor nào.
- [ ] **Bước 4:** chạy `uv run pytest` → PASS (test `evals` không chạy mặc định).
- [ ] **Bước 5:** chạy tay để kiểm tra khói. Không cần đạt mục tiêu, chỉ cần không còn lỗi extractor do code.
  - Ollama: trên Colab, chạy `uv run python -m evals.ocr run --dataset <golden> --extractor ollama`.
  - Gemini: chạy cùng lệnh với `--extractor gemini` nếu đã có key.
- [ ] **Bước 6:** commit `feat(ai): run OCR evals against Gemini and Ollama`.

---

## PR 3: tra cứu HĐĐT và chấm điểm lại (`feat/ai-einvoice-verification`)

### Task 8: domain tra cứu, port, adapter JSON

**Files:**

- Create: `svc/src/insurbank_ai/domain/invoice/verification.py`, `svc/src/insurbank_ai/application/ports/einvoice.py`, `svc/src/insurbank_ai/infrastructure/einvoice/json_registry.py`
- Modify: `svc/src/insurbank_ai/domain/invoice/validation.py` (thêm 3 `FindingCode`)
- Test: `svc/tests/unit/domain/invoice/test_verification.py`, `svc/tests/unit/infrastructure/test_json_registry.py`

**Interfaces (Produces):**

```python
# domain/invoice/verification.py
class VerificationStatus(StrEnum): VERIFIED; MISMATCH; NOT_FOUND; UNAVAILABLE; NOT_ELIGIBLE
@dataclass(frozen=True)
class FieldMismatch: field: str; registered: str; read: str
@dataclass(frozen=True)
class VerificationResult: status: VerificationStatus; mismatches: tuple[FieldMismatch, ...] = (); detail: str | None = None
KEY_FIELDS: Final = ("seller_tax_code", "invoice_symbol", "invoice_no")
COMPARED_FIELDS: Final = ("issue_date", "total_amount")
def verification_findings(result: VerificationResult) -> tuple[Finding, ...]
    # NOT_FOUND → 1 Finding(EINVOICE_NOT_FOUND, "invoice_no"); MISMATCH → 1 Finding(EINVOICE_MISMATCH, field) mỗi trường;
    # UNAVAILABLE → 1 Finding(EINVOICE_UNAVAILABLE, "einvoice"); VERIFIED/NOT_ELIGIBLE → ()
def needs_review(findings: Sequence[Finding]) -> tuple[bool, tuple[str, ...]]   # (review_required, review_reasons: mã duy nhất, giữ thứ tự)

# validation.py: FindingCode thêm EINVOICE_NOT_FOUND, EINVOICE_MISMATCH, EINVOICE_UNAVAILABLE

# application/ports/einvoice.py
class EInvoiceVerificationPort(Protocol):
    async def verify(self, extraction: InvoiceExtraction) -> VerificationResult: ...

# infrastructure/einvoice/json_registry.py
class JsonEInvoiceRegistry:
    def __init__(self, path: Path | None) -> None   # đọc file một lần; None hoặc file thiếu/hỏng → mọi verify trả UNAVAILABLE
```

So sánh `issue_date` theo ISO; `total_amount` theo giá trị `Decimal`. Phiếu viết tay trả `NOT_ELIGIBLE`; thiếu trường khóa trả `NOT_FOUND` với `detail` nêu trường thiếu.

- [ ] **Bước 1: test hỏng.**
  - `test_verification.py`: bảng đủ 5 trạng thái → findings; `test_unavailable_always_requires_review`; `test_not_eligible_does_not_require_review`.
  - `test_json_registry.py` (registry tự dựng trong `tmp_path`):
    - `test_exact_match_is_verified`;
    - `test_total_differs_is_mismatch_with_registered_and_read`;
    - `test_unknown_key_is_not_found`;
    - `test_missing_key_field_is_not_found_with_detail`;
    - `test_handwritten_slip_is_not_eligible`;
    - `test_missing_or_corrupt_file_is_unavailable`.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực.
- [ ] **Bước 4:** chạy `uv run pytest tests/unit` → PASS. `test_domain_purity` vẫn xanh.
- [ ] **Bước 5:** commit `feat(ai): add e-invoice verification port and JSON registry adapter`.

### Task 9: bộ chấm điểm thêm bước tra cứu, chấm tiền bằng chữ theo giá trị

**Files:**

- Modify: `svc/evals/ocr/runner.py`, `svc/evals/ocr/metrics.py`, `svc/evals/ocr/report.py`, `svc/evals/README.md`
- Create: `svc/evals/ocr/expectations.py`
- Test: `svc/tests/unit/ocr_eval/test_metrics.py`, `svc/tests/unit/ocr_eval/test_expectations.py`, `svc/tests/unit/ocr_eval/test_week5_targets.py`

**Interfaces (Produces):**

```python
# evals/ocr/expectations.py: nhãn suy từ cấu tạo đặc tả, KHÔNG chạy bộ kiểm tra
DETECTABLE: Final[frozenset[TamperKind]]      # WEEK5_DETECTABLE | {TamperKind.UNKNOWN_TAX_CODE}
def expected_codes(spec: InvoiceSpec) -> frozenset[FindingCode]
    # labels.expected_findings ∪ {EINVOICE_NOT_FOUND nếu registry_entry(spec) is None và không phải phiếu viết tay}
    # ∪ {EINVOICE_MISMATCH nếu tampering.original chạm "issue_date" hoặc "total_amount"}
# runner: run(..., verifier: EInvoiceVerificationPort | None = None); findings = validate() + verification_findings()
# metrics: amount_in_words đúng khi parse_words hai bên bằng nhau; thêm field "amount_in_words_literal" vào EXTRA_FIELDS
```

**Không đổi** `EXPECTED_FINDINGS` hay `GENERATOR_VERSION` trong `evals/datagen/spec.py`, để bộ dữ liệu `gen1-seed20261115` trên Colab và Drive vẫn dùng được.

- [ ] **Bước 1: test hỏng.**
  - `test_expectations.py`:
    - `test_unknown_tax_code_expects_not_found`;
    - `test_total_overwrite_expects_mismatch_too`;
    - `test_clean_invoice_expects_nothing`;
    - `test_duplicate_invoice_no_stays_undetectable`.
  - `test_metrics.py`:
    - `test_amount_in_words_synonym_counts_as_correct` ("mốt"/"một", "nghìn"/"ngàn");
    - `test_literal_mismatch_reported_in_extra_field`;
    - `test_unparseable_words_on_either_side_is_wrong`.
  - `test_week5_targets.py`: đổi `WEEK5_DETECTABLE` thành `DETECTABLE`; runner nhận `JsonEInvoiceRegistry(<dataset>/einvoice_registry.json)`; giữ nguyên ngưỡng.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực.
  - `metrics.summarize` dùng `expected_codes(spec)` thay `labels.expected_findings`, và `DETECTABLE` thay `WEEK5_DETECTABLE`.
  - CLI tự dựng `JsonEInvoiceRegistry` từ `<dataset>/einvoice_registry.json`.
  - `evals/README.md` ghi định nghĩa mới.
- [ ] **Bước 4:** chạy `uv run pytest` → PASS. Nếu ngưỡng tuần 5 đổi kết quả, giải thích trong PR (CLAUDE.md của service).
- [ ] **Bước 5:** commit `feat(ai): score e-invoice verification and amount words by value`.

---

## PR 4: độ tin cậy đo được (`feat/ai-ocr-confidence`)

### Task 10: tình huống kiểm tra của từng trường

**Files:**

- Modify: `svc/src/insurbank_ai/domain/invoice/validation.py`
- Create: `svc/src/insurbank_ai/domain/invoice/confidence.py`
- Test: `svc/tests/unit/domain/invoice/test_validation.py` (thêm), `svc/tests/unit/domain/invoice/test_confidence.py`

**Interfaces (Produces):**

```python
# validation.py
class CheckKind(StrEnum): FORMAT_TAX_CODE; FORMAT_SYMBOL; LINE_ARITHMETIC; LINE_SUM; VAT; TOTAL; AMOUNT_WORDS; DATES
@dataclass(frozen=True)
class ValidationOutcome: findings: tuple[Finding, ...]; checks_run: frozenset[CheckKind]
def validate_detailed(extraction: InvoiceExtraction) -> ValidationOutcome
def validate(extraction: InvoiceExtraction) -> tuple[Finding, ...]   # = validate_detailed(x).findings, giữ nguyên hành vi

# confidence.py
class CheckSituation(StrEnum): MISSING; FLAGGED; CROSS_CHECKED; FORMAT_ONLY; UNCHECKED
CONFIDENCE_FIELDS: Final = ("invoice_symbol", "invoice_no", "issue_date", "seller_tax_code", "buyer_name",
                            "subtotal", "vat_amount", "total_amount", "amount_in_words")
def field_situations(extraction: InvoiceExtraction, outcome: ValidationOutcome,
                     verification: VerificationResult) -> dict[str, CheckSituation]
```

Bảng "kiểm tra chạm trường" (ưu tiên: MISSING > FLAGGED > CROSS_CHECKED > FORMAT_ONLY > UNCHECKED):

| Nguồn | Trường | Loại |
| --- | --- | --- |
| `FORMAT_TAX_CODE` | `seller_tax_code` | định dạng |
| `FORMAT_SYMBOL` | `invoice_symbol` | định dạng |
| `LINE_SUM` | `subtotal` | chéo |
| `VAT` | `vat_amount`, `subtotal` | chéo |
| `TOTAL` | `total_amount`, `subtotal`, `vat_amount` | chéo |
| `AMOUNT_WORDS` | `amount_in_words`, `total_amount` | chéo |
| `DATES` | `issue_date` | chéo |
| verification `VERIFIED` | `seller_tax_code`, `invoice_symbol`, `invoice_no`, `issue_date`, `total_amount` | chéo |
| verification `NOT_FOUND` | ba trường khóa | FLAGGED |
| verification `MISMATCH` | các trường trong `mismatches` | FLAGGED |
| finding có `field` = trường | trường đó | FLAGGED |

Một kiểm tra **đã chạy** khi đủ dữ liệu đầu vào. Ví dụ `LINE_SUM` cần mọi `amount` dòng và `subtotal`. Hiện nay `validate()` lặng lẽ bỏ qua kiểm tra thiếu đầu vào; `validate_detailed` ghi lại điều đó.

- [ ] **Bước 1: test hỏng.**
  - `test_validation.py`:
    - `test_checks_run_skips_line_sum_without_subtotal`;
    - `test_validate_equals_detailed_findings_on_all_golden_specs`.
  - `test_confidence.py`:
    - `test_buyer_name_is_unchecked`;
    - `test_missing_wins_over_everything`;
    - `test_total_cross_checked_when_words_check_passes`;
    - `test_symbol_format_only_when_not_verified`;
    - `test_verified_invoice_no_is_cross_checked`;
    - `test_not_found_flags_key_fields`;
    - `test_mismatch_flags_only_mismatched_fields`.
  - Trong `tests/unit/ocr_eval`: `test_confidence_fields_equal_eval_critical_fields`.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực. Thứ tự findings của `validate()` không đổi.
- [ ] **Bước 4:** chạy `uv run pytest` → PASS.
- [ ] **Bước 5:** commit `feat(ai): classify per-field check situations for confidence`.

### Task 11: bảng độ tin cậy lúc chạy

**Files:**

- Create: `svc/src/insurbank_ai/application/ocr/confidence_table.py`, `svc/src/insurbank_ai/resources/confidence/.gitkeep`
- Test: `svc/tests/unit/application/test_confidence_table.py`

**Interfaces (Produces):**

```python
@dataclass(frozen=True)
class Cell: n: int; hits: int
@dataclass(frozen=True)
class ConfidenceTable:
    table_id: str; model: str; model_digest: str | None; prompt_version: str; dataset_version: str
    built_on: date; ece: float
    cells: Mapping[tuple[str, CheckSituation], Cell]; field_totals: Mapping[str, Cell]
    def matches(self, model: str | None, model_digest: str | None, prompt_version: str | None) -> bool
    def confidence(self, field: str, situation: CheckSituation) -> float
def table_to_dict(table: ConfidenceTable) -> dict[str, object]
def table_from_dict(data: Mapping[str, Any]) -> ConfidenceTable
def load_tables(directory: Path) -> tuple[ConfidenceTable, ...]      # mọi *.json trong thư mục
def field_confidence(tables: Sequence[ConfidenceTable], result: ExtractionResult,
                     situations: Mapping[str, CheckSituation]) -> tuple[dict[str, float | None], str | None]
    # (map cho mọi CONFIDENCE_FIELDS, table_id); không bảng nào khớp → (toàn None, None)
```

- [ ] **Bước 1: test hỏng.**
  - `test_laplace_smoothing`: `Cell(98, 97)` → `0.98`.
  - `test_small_cell_uses_field_total`: `n=19` → dùng `field_totals`.
  - `test_unknown_cell_uses_field_total`.
  - `test_no_matching_table_gives_all_none`: lệch digest, hoặc lệch `prompt_version`.
  - `test_gemini_table_matches_with_none_digest`.
  - `test_round_trip_dict`.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực.
- [ ] **Bước 4:** chạy → PASS.
- [ ] **Bước 5:** commit `feat(ai): add measured field confidence lookup`.

### Task 12: lệnh `calibrate`, ECE, đo thật, báo cáo tóm tắt

**Files:**

- Create: `svc/evals/ocr/calibrate.py`, `docs/evals/2026-12-ocr-week6.md`, bảng `svc/src/insurbank_ai/resources/confidence/<model>-<prompt>.json`
- Modify: `svc/evals/ocr/__main__.py`, `svc/evals/README.md`, `svc/README.md`, `README.md` gốc
- Test: `svc/tests/unit/ocr_eval/test_calibrate.py`

**Interfaces (Produces):**

```python
def split(doc_ids: Sequence[str]) -> tuple[frozenset[str], frozenset[str]]   # (dựng: số cuối doc_id chẵn, giữ lại: lẻ)
def build_table(dataset: EvalDataset, extractions: Sequence[StoredExtraction], *, built_on: date) -> ConfidenceTable
def expected_calibration_error(points: Sequence[tuple[float, bool]], bins: int = 10) -> float
# CLI: python -m evals.ocr calibrate --dataset <calibration> --run <thư mục report> --out <file.json>
```

`StoredExtraction` là một dòng `extractions.jsonl` (Task 7). Mỗi tài liệu được tính lại tình huống bằng `validate_detailed` + `JsonEInvoiceRegistry`; trường đúng hay sai lấy từ `field_checks` của metrics.

- [ ] **Bước 1: test hỏng.**
  - `test_ece_perfectly_calibrated_is_zero`: 10 điểm 0,9 với 9 đúng → `0.0`.
  - `test_ece_known_value`: 4 điểm `(0.9, True), (0.9, False), (0.1, False), (0.1, False)` → `pytest.approx(0.25)`. Phép tính ghi trong docstring: khoảng [0,9; 1,0) có độ đúng 0,5, độ tin 0,9, trọng số 0,5 → 0,2; khoảng [0,1; 0,2) có độ đúng 0, độ tin 0,1, trọng số 0,5 → 0,05.
  - `test_split_is_deterministic_even_odd`.
  - `test_build_table_counts_cells_from_stored_run`: dataset 4 tài liệu dựng tay.
  - `test_errors_are_excluded_from_table`.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực. Báo cáo calibrate ghi ECE tổng và bảng độ tin cậy theo khoảng, kèm câu cảnh báo `SYNTHETIC_WARNING`.
- [ ] **Bước 4:** chạy `uv run pytest` → PASS.
- [ ] **Bước 5: đo thật** (tay, ngoài CI):
  - Ollama 8b-instruct: chạy trên Colab T4 với notebook spike v2, đổi bước chạy thành `python -m evals.ocr run ... --extractor ollama` trên golden và hiệu chỉnh 300, rồi `calibrate`. Lấy digest bằng `ollama show` và ghi vào `OLLAMA_VISION_DIGEST`.
  - Gemini: chạy cùng các bước khi có key. Trước đó, đo golden với `GEMINI_THINKING` bật và tắt, chọn một, ghi lựa chọn vào báo cáo.
  - So với bảng 6.1. **Trượt** thì làm theo mục 6.1: tạo `ocr_invoice.v2.md` (v1 chuyển `status: retired`), đo lại, dựng lại bảng; tối đa 2 vòng, sau đó ghi kết quả thật.
- [ ] **Bước 6:** commit bảng JSON vào `resources/confidence/`. Viết `docs/evals/2026-12-ocr-week6.md` (tiếng Việt, chỉ số tổng hợp, không có `raw_output`, có câu cảnh báo). Thêm bảng tóm tắt tiếng Anh vào hai README.
- [ ] **Bước 7:** commit `feat(ai): calibrate OCR field confidence and publish week 6 results`.

---

## PR 5: endpoint bất đồng bộ (`feat/ai-ocr-async-api`)

PR 5 chỉ cần PR 3 đã merge, không chờ Task 12. Trước khi có bảng độ tin cậy, `field_confidence` toàn `null`, đúng thiết kế.

### Task 13: Alembic và bảng `ocr_job`

**Files:**

- Create: `svc/alembic.ini`, `svc/alembic/env.py`, `svc/alembic/script.py.mako`, `svc/alembic/versions/0001_create_ocr_job.py`
- Modify: `svc/alembic/README.md`, `.github/workflows/ai-ci.yml` (thêm job `integration` chạy `uv run pytest -m integration`; runner `ubuntu-latest` có Docker)
- Test: `svc/tests/integration/conftest.py`, `svc/tests/integration/test_migrations.py`

Migration tạo bảng đúng mục 5.7. Ràng buộc bắt buộc:

- `ck_ocr_job_status`: `status IN ('PENDING','PROCESSING','SUCCEEDED','FAILED')`
- `ck_ocr_job_invoice_type`, `ck_ocr_job_data_class`
- `ck_ocr_job_attempts`: `attempts BETWEEN 0 AND 3`
- `ck_ocr_job_failed_has_reason`: `status <> 'FAILED' OR failure_reason IS NOT NULL`
- `ck_ocr_job_succeeded_has_result`: `status <> 'SUCCEEDED' OR result IS NOT NULL OR purged_at IS NOT NULL`
- `uq_ocr_job_active_image`: UNIQUE (`client_id`, `subject`, `invoice_type`, `image_sha256`) WHERE `status <> 'FAILED' AND purged_at IS NULL`
- `ix_ocr_job_claimable`: (`status`, `locked_until`, `created_at`) WHERE `status IN ('PENDING','PROCESSING')`

`env.py` chạy async với `DATABASE_URL`. Fixture `pg_url` khởi động `pgvector/pgvector:pg16` bằng Testcontainers.

- [ ] **Bước 1: test hỏng** (marker `integration`):
  - `test_upgrade_from_empty_creates_ocr_job`.
  - `test_checks_reject_failed_without_reason`.
  - `test_partial_unique_allows_resubmit_after_failed_or_purged`.
  - `test_downgrade_then_upgrade`.
- [ ] **Bước 2:** `uv run pytest -m integration tests/integration/test_migrations.py -v` → FAIL.
- [ ] **Bước 3:** hiện thực.
- [ ] **Bước 4:** chạy → PASS. Chạy `make infra-up` rồi `uv run alembic upgrade head` trên `ai_db` local.
- [ ] **Bước 5:** commit `feat(ai): add Alembic and ocr_job table`.

### Task 14: repository job

**Files:**

- Create: `svc/src/insurbank_ai/application/ports/ocr_jobs.py`, `svc/src/insurbank_ai/application/ports/system.py`, `svc/src/insurbank_ai/infrastructure/persistence/ocr_job_repository.py`, `svc/src/insurbank_ai/infrastructure/persistence/db.py`, `svc/src/insurbank_ai/infrastructure/system.py`
- Test: `svc/tests/integration/test_ocr_job_repository.py`

**Interfaces (Produces):**

```python
# ports/system.py
class Clock(Protocol): def now(self) -> datetime: ...          # UTC, có tzinfo
class IdGenerator(Protocol): def new_id(self) -> UUID: ...     # UUIDv7

# ports/ocr_jobs.py
class JobStatus(StrEnum): PENDING; PROCESSING; SUCCEEDED; FAILED
@dataclass(frozen=True)
class Owner: client_id: str; subject: str
@dataclass(frozen=True)
class NewJob: owner: Owner; invoice_type: InvoiceType; image: bytes; image_sha256: str; data_class: DataClass
@dataclass(frozen=True)
class ClaimedJob: id: UUID; lease_token: UUID; attempts: int; invoice_type: InvoiceType; image: bytes; data_class: DataClass
@dataclass(frozen=True)
class JobView: id: UUID; status: JobStatus; created_at: datetime; completed_at: datetime | None
    failure_reason: str | None; result: Mapping[str, object] | None; extractor: Mapping[str, str | None] | None
    purged_at: datetime | None
@dataclass(frozen=True)
class CompletedJob: result: Mapping[str, object]; raw_output: str; extractor_id: str; model: str | None
    model_digest: str | None; prompt_version: str | None; fallback_reason: str | None
class OcrJobRepository(Protocol):
    async def submit(self, job: NewJob) -> JobView                       # trả job đang có nếu trùng ảnh
    async def get(self, job_id: UUID, owner: Owner) -> JobView | None    # None nếu không có hoặc khác chủ
    async def claim(self, lease: timedelta) -> ClaimedJob | None
    async def complete(self, job: ClaimedJob, done: CompletedJob) -> bool   # False nếu lease_token không khớp
    async def fail(self, job: ClaimedJob, reason: str, raw_output: str | None = None) -> bool
    async def release(self, job: ClaimedJob, retry_after: timedelta) -> bool  # về PENDING, hoặc FAILED/EXTRACTORS_UNAVAILABLE nếu attempts == 3
    async def expire_exhausted(self) -> int                              # PROCESSING hết hạn giữ và attempts == 3 → FAILED/ATTEMPTS_EXHAUSTED
    async def purge(self, older_than: timedelta) -> int
```

`claim` dùng một câu `UPDATE ... WHERE id = (SELECT ... FOR UPDATE SKIP LOCKED LIMIT 1) RETURNING`; `now` lấy từ `Clock` và truyền làm tham số. `submit` bắt `IntegrityError` của `uq_ocr_job_active_image` rồi đọc lại job đang có. Repository dùng SQLAlchemy Core.

- [ ] **Bước 1: test hỏng** (marker `integration`, `Clock` giả điều khiển được):
  - `test_concurrent_workers_complete_each_job_exactly_once`: 4 worker × 20 job; đếm `complete == True` đúng 20, mỗi id một lần.
  - `test_expired_lease_is_reclaimed_and_stale_complete_is_rejected`.
  - `test_worker_crash_after_model_reply_is_recovered`: claim, không complete, đẩy giờ quá hạn giữ, worker khác claim được (Trọng tâm review 5).
  - `test_concurrent_submit_same_image_returns_one_job` (Trọng tâm review 4).
  - `test_get_hides_other_owners_job`: khác `subject`, cùng `client_id` → `None`.
  - `test_release_backs_off_then_fails_on_third_attempt`.
  - `test_purge_clears_payload_keeps_audit_columns`.
  - `test_complete_clears_image`.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực, kèm `SystemClock` và `UuidV7Generator` trong `infrastructure/system.py`.
  - Python 3.12 chưa có `uuid.uuid7`, nên tự viết theo RFC 9562 bằng `Clock` (ms) và `os.urandom`, không thêm dependency.
  - Thêm unit test `tests/unit/infrastructure/test_system.py::test_uuid7_has_version_7_variant_and_time_order`.
- [ ] **Bước 4:** chạy → PASS.
- [ ] **Bước 5:** commit `feat(ai): add OCR job repository with lease-based claiming`.

### Task 15: use case xử lý job

**Files:**

- Create: `svc/src/insurbank_ai/application/ocr/process_job.py`, `svc/src/insurbank_ai/application/ocr/submit_job.py`
- Test: `svc/tests/unit/application/test_process_job.py`, `svc/tests/unit/application/test_submit_job.py`

**Interfaces (Produces):**

```python
class SubmitOcrJob:
    def __init__(self, repo: OcrJobRepository, max_bytes: int) -> None
    async def __call__(self, owner: Owner, invoice_type: InvoiceType, image: bytes, content_type: str) -> JobView
    # ném ImageTooLarge, UnsupportedImageType (kiểm magic bytes PNG/JPEG, không tin content_type)
class ProcessOcrJob:
    def __init__(self, repo: OcrJobRepository, extractor: VisionExtractorPort, verifier: EInvoiceVerificationPort,
                 tables: Sequence[ConfidenceTable], lease: timedelta, backoff: Sequence[timedelta]) -> None
    async def run_once(self) -> bool    # False nếu không có job
```

`result` dựng bằng `invoice_to_dict` + findings (`code`, `field`, `expected`, `actual`) + `verification` + `field_confidence` + `confidence_table` + `review_required` + `review_reasons`. `ExtractionUnparseable` → `fail("EXTRACTION_UNPARSEABLE", raw_output)`. `ExtractorUnavailable` → `release(backoff[attempts - 1])`. Lỗi không lường trước → log, gọi `release`, không để vòng lặp worker chết.

- [ ] **Bước 1: test hỏng**, dùng repository và extractor giả trong bộ nhớ:
  - `test_success_writes_result_with_findings_verification_and_null_confidence_without_table`.
  - `test_review_required_when_any_finding`.
  - `test_unparseable_fails_without_retry`.
  - `test_unavailable_releases_with_backoff_30s_then_120s`.
  - `test_lost_lease_result_is_discarded_and_logged`.
  - `test_png_magic_bytes_checked_not_content_type`.
  - `test_image_over_5mb_rejected`.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực.
- [ ] **Bước 4:** chạy → PASS.
- [ ] **Bước 5:** commit `feat(ai): add OCR submit and process use cases`.

### Task 16: worker, xác thực JWT, API, hợp đồng, tài liệu

**Files:**

- Create: `svc/src/insurbank_ai/infrastructure/ocr_worker.py`, `svc/src/insurbank_ai/api/v1/ocr.py`, `svc/src/insurbank_ai/api/v1/problems.py`, `svc/src/insurbank_ai/api/v1/auth.py`, `svc/src/insurbank_ai/api/v1/schemas.py`
- Modify: `svc/src/insurbank_ai/main.py` (lifespan: dựng engine, adapter, `check_ready`, bảng độ tin cậy, chạy worker + vòng dọn dữ liệu), `contracts/openapi/ai-service.yaml`, `docs/architecture.md`, `svc/README.md`, `README.md` gốc, `svc/CLAUDE.md`, `svc/pyproject.toml` (`pyjwt[crypto]`)
- Test: `svc/tests/unit/api/test_ocr_api.py`, `svc/tests/unit/api/test_auth.py`, `svc/tests/unit/infrastructure/test_ocr_worker.py`

**Interfaces:**

- Consumes: `SubmitOcrJob`, `ProcessOcrJob`, `OcrJobRepository.get`, `expire_exhausted`, `purge`.
- Produces:
  - `Depends(current_owner) -> Owner`: JWT kiểm bằng JWKS lấy từ `{JWT_ISSUER_URI}/.well-known/openid-configuration`, kiểm `iss` và `exp`; `client_id = azp or sub`, `subject = sub`.
  - `OcrWorker(process: ProcessOcrJob, repo, concurrency: int, idle_poll: float = 2.0)` với `start()` / `stop()`.

Các bước:

- [ ] **Bước 1: test hỏng.**
  - `test_ocr_api.py`, dùng `TestClient` với dependency override bằng repository giả:
    - `test_post_returns_202_with_location_and_retry_after`;
    - `test_resubmit_returns_same_job_id`;
    - `test_get_other_owner_is_404_problem`;
    - `test_413_415_422_are_problem_details_with_insurbank_type`;
    - `test_money_serialized_as_decimal_strings`, assert `result.extraction.total_amount == "16300000"`;
    - `test_purged_job_returns_null_result_with_purged_at`;
    - `test_health_needs_no_auth`.
  - `test_auth.py`, dùng khóa RSA sinh trong test và JWKS giả:
    - `test_missing_or_bad_token_is_401`;
    - `test_owner_from_azp_and_sub`;
    - `test_wrong_issuer_is_401`.
  - `test_ocr_worker.py`:
    - `test_worker_survives_exception_in_process`;
    - `test_stop_waits_for_in_flight_job`.
- [ ] **Bước 2:** chạy → FAIL.
- [ ] **Bước 3:** hiện thực.
  - Problem `type`: `https://insurbank.dev/problems/ocr-image-too-large`, `ocr-unsupported-media-type`, `ocr-invalid-invoice-type`, `ocr-job-not-found`, `unauthorized`.
  - Thêm middleware `correlation_id` nếu chưa có: đọc `X-Correlation-Id` hoặc tạo mới, gắn vào `structlog` contextvars.
- [ ] **Bước 4:** chạy `uv run pytest` và `uv run pytest -m integration` → PASS.
- [ ] **Bước 5: cập nhật hợp đồng và tài liệu.**
  - `ai-service.yaml`: theo mục 5.8 (schema 2, `OcrJob`, `Finding`, `Verification`, tiền dạng chuỗi kể cả `/v1/claims/assess`, `Location` tương đối, mô tả `field_confidence`).
  - `architecture.md`: sơ đồ tuần tự POST rồi GET.
  - Các README (tiếng Anh): cách chạy OCR local (`VISION_PROVIDER=ollama`, `uv run alembic upgrade head`).
  - `svc/CLAUDE.md`: quy tắc cổng nhãn, job, Alembic.
- [ ] **Bước 6: kiểm tra khói local.**
  - Chạy `make infra-up`, rồi `uv run alembic upgrade head`.
  - Chạy `uv run uvicorn insurbank_ai.main:app --port 8083` với `VISION_PROVIDER=ollama` và model `qwen3-vl:4b-instruct` (CPU, không có bảng nên confidence `null`).
  - POST ảnh golden H4. GET tới khi `SUCCEEDED`, kiểm `review_required == true` (H4 là `TOTAL_OVERWRITE`).
- [ ] **Bước 7:** commit `feat(ai): expose async OCR jobs API with JWT owners`.

---

## Lựa chọn của kế hoạch này (chưa có trong thiết kế)

- `ExtractionResult` có thêm `fallback_reason` (mục 5.2 định ghi ngoài port). Đây là cách duy nhất để worker biết lý do khi chỉ nhận kết quả từ port; trường này có mặc định `None` nên không ảnh hưởng chỗ khác.
- Codec `invoice_to_dict` / `invoice_from_dict` chuyển từ `evals/datagen/spec.py` vào `src` (runtime cần, mà `src` không được import `evals`).
- Ba `FindingCode` mới cho tra cứu HĐĐT, để `review_required` và metric dùng chung một cơ chế. Nhãn mong đợi cho tra cứu suy từ cấu tạo đặc tả trong `evals/ocr/expectations.py`. Không đổi `EXPECTED_FINDINGS` hay `GENERATOR_VERSION`, nên bộ dữ liệu `gen1` vẫn dùng được.
- Thêm `validate_detailed()` để biết kiểm tra nào đã chạy; `validate()` giữ nguyên hành vi.
- Bộ chấm điểm lưu `extractions.jsonl`, để `calibrate` chạy lại offline mà không gọi lại model.
- Prompt chọn theo front matter `status: active`; vòng sửa prompt tạo `v2` và chuyển `v1` sang `retired`.
