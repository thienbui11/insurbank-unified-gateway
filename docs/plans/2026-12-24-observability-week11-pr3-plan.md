# Kế hoạch triển khai PR 3: số liệu của AI Service

> **Cho agent thực thi:** BẮT BUỘC dùng sub-skill `superpowers:subagent-driven-development` hoặc `superpowers:executing-plans` để làm từng task. Các bước dùng checkbox (`- [ ]`).

**Mục tiêu:** nhìn dashboard là biết model nào đang được gọi, mất bao lâu, trả lời có dùng được không, có phải chuyển sang model local không, tốn bao nhiêu token; AI Service chết thì `ServiceDown` bật sau khoảng 1 phút.

**Kiến trúc:** một lớp bọc quanh từng adapter model (`gemini`, `ollama`) đo thời gian, kết quả và token; chuỗi dự phòng báo mỗi lần chuyển model. Số liệu nằm trong registry riêng của ứng dụng và trả ở `GET /metrics`. Adapter đọc số token từ phản hồi và đưa ra ngoài qua một trường tùy chọn của port. Application và domain không biết gì về số liệu.

**Công nghệ:** Python 3.12, FastAPI, `prometheus-client` 0.26 (đã có trong `pyproject.toml`), pytest; Prometheus 3.13, Grafana 13.4. Không thêm thư viện.

**Trạng thái:** Thien duyệt kế hoạch này ngày 24/12/2026, làm native.

**Thiết kế (duyệt 24/12/2026):** [2026-12-24-observability-week11-design.md](2026-12-24-observability-week11-design.md), mục 4.3, 4.5, 5, 7. PR 1 đã vào `main` (`8bfa1ae`). PR 2 là PR 52, chưa merge lúc viết kế hoạch này.

**Viết tắt:** `AI` = `services/ai-intelligent-service`, `SRC` = `AI/src/insurbank_ai`, `UT` = `AI/tests/unit`, `O` = `infra/observability`, `RUN` = `docs/runbook-alerts.md`.

## Ràng buộc chung

- Không migration mới, không đổi API nghiệp vụ, không đổi prompt, timeout hay thứ tự dự phòng, không thêm cảnh báo. OpenAPI chỉ thêm `/metrics`.
- Nhãn chỉ nhận giá trị từ tập đóng. Không có tên model, mã job, `claimId`, chủ sở hữu, nội dung hóa đơn hay prompt trong nhãn.
- Mọi chuỗi số liệu của mình có mặt với giá trị 0 ngay khi khởi động.
- Ghi số liệu hỏng thì chỉ log loại lỗi; kết quả hoặc lỗi gốc của lời gọi model giữ nguyên.
- `domain/` và `application/` không import `prometheus_client`.
- `ruff check`, `ruff format --check` và `mypy --strict` sạch. Tên số liệu, tiêu đề dashboard, README: tiếng Anh. Docstring, runbook, ADR: tiếng Việt.
- `make observability-test` ở máy: đặt `COMPOSE_PROJECT_NAME=insurbank-demo-obs ENV_FILE=.env.example`. Không đụng project `insurbank` hay volume của Thien, không `down -v`.
- Commit theo Conventional Commits, kết thúc bằng dòng `Co-Authored-By` của phiên. Duyệt kế hoạch này là cho phép commit cục bộ. **Push và mở PR phải hỏi Thien riêng.**

## Trọng tâm review

Năm tình huống thiết kế ngụ ý nhưng bảng test ở mục 5 chưa nêu. Test nằm ở task sở hữu:

1. **LLM chậm quá trần `CLAIM_AUDIT_TIMEOUT_SECONDS`:** bước thẩm định hủy lời gọi, nên phải thấy nó trong số liệu, nếu không dashboard ghi "AI bình thường" đúng lúc mọi hồ sơ đang rơi sang người duyệt (Task 2).
2. **Bọc adapter làm mất bước kiểm model lúc khởi động:** chuỗi dự phòng chỉ gọi `check_ready()` khi adapter có hàm đó. Model thinking hoặc sai digest vẫn phải chặn khởi động (Task 2).
3. **Phản hồi của model thiếu số token, hoặc số token không phải số nguyên không âm:** kết quả đọc hóa đơn vẫn dùng được như cũ (Task 1).
4. **Ollama chiếm hết CPU lúc đọc hóa đơn:** `/metrics` vẫn trả lời trong 14 giây, `ServiceDown` không bật nhầm (Task 5, đo thật).
5. **Đổi tên số liệu trong Python mà quên sửa dashboard:** CI của AI Service phải đỏ (Task 4).

## Điểm lệch so với thiết kế (đã kiểm khi lập kế hoạch)

| Điểm | Lý do |
| --- | --- |
| `outcome` có thêm `cancelled` và `error` ngoài `ok`, `unavailable`, `unparseable` | Trần 90 giây của bước thẩm định là `asyncio.timeout`, nó hủy tác vụ bằng `CancelledError`, không phải `Exception`. Đã thử: phép đo kiểu thông thường không ghi gì cho lời gọi bị hủy. Timeout của Ollama là 120 giây nên lời gọi chậm luôn kết thúc theo đường này. `error` dành cho lỗi không lường trước |
| Token cũng được tính khi đầu ra không đọc được | Đầu ra bị cắt vì chạm trần token là lần tốn token nhiều nhất. Bỏ qua nó thì số liệu thấp hơn thật |
| Đếm chuyển model ngay lúc quyết định chuyển, không đợi model local trả lời | Gemini hết hạn mức **và** Ollama cũng chết là lúc cần thấy nhất. Log hiện tại chỉ ghi khi model local thành công |
| Mỗi ứng dụng có `CollectorRegistry` riêng, không dùng registry toàn cục | Test tạo nhiều ứng dụng trong một tiến trình; registry toàn cục báo lỗi trùng tên |
| Dashboard `Claims` đổi tiêu đề thành `Claims & AI`, giữ `uid` và tên file | Đúng mục 4.5; link cũ vẫn mở được |

**Giới hạn biết trước, ghi vào mô tả ô hoặc báo cáo:**

- Đầu ra thẩm định qua được port nhưng sai schema nghiệp vụ được đếm là `ok`. Hồ sơ đó sang người duyệt, lý do nằm trong kết quả thẩm định. Hiếm, vì cả hai model đều bị ràng buộc sinh theo JSON Schema.
- Lời gọi chỉ được đếm khi xong. Một lần OCR đang chạy 10 phút chưa thấy ở đây; `ClaimSubmissionWaiting` lo trường hợp treo.
- Không đo lời gọi embedding: nó có trần 5 giây và tự về tra cứu từ vựng.
- Trên Windows `prometheus-client` không có `process_start_time_seconds` (đọc từ `/proc`). Không cảnh báo nào của AI cần nó; thêm cảnh báo kiểu `increase()` cho AI thì phải xử lý trước (ADR-0018, quyết định 6).

---

Nhánh `feat/ai-service-metrics`, tạo từ đỉnh của PR 52 (`cbf57cd`) vì Task 4 sửa tiếp `claims.json`, `check.py` và runbook của PR đó. PR 52 phải merge trước khi mở PR này. Commit đầu tiên là kế hoạch này: `docs(plans): plan the AI Service metrics part of week 11`.

### Task 1: đọc số token từ phản hồi của model

**Files:**

- Create: `SRC/application/ports/usage.py`, `SRC/infrastructure/llm/usage.py`, `UT/infrastructure/llm/test_usage.py`
- Modify: `SRC/application/ports/{vision,chat}.py`, `SRC/infrastructure/llm/{gemini_vision,gemini_chat,ollama_vision,ollama_chat}.py`, bốn file test tương ứng trong `UT/infrastructure/llm/`

**Interfaces, Produces:**

- `TokenUsage(input_tokens: int | None, output_tokens: int | None)`: dataclass đóng băng trong `application/ports/usage.py`.
- Trường mới `usage: TokenUsage | None = None` ở `ExtractionResult`, `ChatCompletion`, `ExtractionUnparseable`, `ChatOutputError`.
- `gemini_usage(payload: Mapping[str, Any]) -> TokenUsage | None`, `ollama_usage(payload: Mapping[str, Any]) -> TokenUsage | None`: không bao giờ ném lỗi.

| Nguồn | `input_tokens` | `output_tokens` |
| --- | --- | --- |
| Gemini `usageMetadata` | `promptTokenCount` | `candidatesTokenCount` + `thoughtsTokenCount` (thiếu thì coi là 0; thiếu cả hai là `None`) |
| Ollama `/api/chat` | `prompt_eval_count` | `eval_count` |

- [ ] **Bước 1: `test_usage.py` trước**

  | Test | Khẳng định |
  | --- | --- |
  | `test_gemini_counts_thinking_as_output` | `{"promptTokenCount": 264, "candidatesTokenCount": 80, "thoughtsTokenCount": 20}` → `TokenUsage(264, 100)` |
  | `test_ollama_reads_eval_counts` | `{"prompt_eval_count": 26, "eval_count": 298}` → `TokenUsage(26, 298)` |
  | `test_missing_counts_are_none` | Payload rỗng, `usageMetadata` là `None` → `None`; Ollama chỉ có `eval_count` → `TokenUsage(None, 298)` |
  | `test_ignores_values_that_are_not_counts` (tham số hóa `-1`, `1.5`, `"26"`, `True`, `[]`) | Trường đó là `None`, không ném |

  Expected: FAIL, chưa có module.
- [ ] **Bước 2: hiện thực** hai hàm và `TokenUsage`. Expected: PASS.
- [ ] **Bước 3: test adapter trước**, thêm vào bốn file có sẵn, dùng lại phản hồi giả của chúng

  | Test (mỗi adapter) | Khẳng định |
  | --- | --- |
  | `test_reports_token_usage` | `result.usage == TokenUsage(...)` đúng số trong phản hồi |
  | `test_reports_token_usage_of_truncated_output` | Bị cắt (`finishReason=MAX_TOKENS` hoặc `done_reason=length`): lỗi ném ra có `usage` đúng số |
  | `test_works_without_token_usage` | Phản hồi không có số token: kết quả như cũ, `usage is None` |

  Expected: FAIL.
- [ ] **Bước 4: hiện thực.** `attach_extractor` không đổi chữ ký; adapter gán `usage` riêng. Kiểm `usage` không lọt vào `result` JSONB hay API: test của `process_job` và `codec` xanh mà không phải sửa.
- [ ] **Bước 5:** `uv run pytest tests/unit/infrastructure/llm tests/unit/application -q`. Expected: xanh.
- [ ] **Bước 6: commit** `feat(ai): read token usage from model responses`

### Task 2: đo mọi lời gọi model

**Files:**

- Create: `SRC/infrastructure/llm/metrics.py`, `SRC/infrastructure/llm/metered.py`, `UT/infrastructure/llm/test_metrics.py`, `UT/infrastructure/llm/test_metered.py`
- Modify: `SRC/infrastructure/llm/{fallback,factory}.py`, `UT/infrastructure/llm/{test_fallback,test_chat_fallback,test_factory}.py`, `AI/tests/evals/test_claim_audit_llm.py` (tham số mới)

**Interfaces, Produces:**

- `Operation` = `vision`, `chat`; `Provider` = `gemini`, `ollama`; `CallOutcome` = `ok`, `unavailable`, `unparseable`, `cancelled`, `error` (đều là `StrEnum`).
- `FALLBACK_REASONS: tuple[str, ...]` trong `fallback.py`: `NOT_SYNTHETIC`, `GEMINI_RATE_LIMITED`, `GEMINI_UNAVAILABLE`, `GEMINI_AUTH`, `GEMINI_BLOCKED`.
- `LlmMetrics(registry: CollectorRegistry)`, hai hàm không bao giờ ném lỗi:
  - `record_call(operation, provider, outcome, seconds: float, usage: TokenUsage | None) -> None`
  - `record_fallback(operation, reason: str) -> None`
- `MeteredVisionExtractor(delegate, provider, metrics, monotonic=time.monotonic)`, `MeteredChatLLM(...)` cùng chữ ký; cả hai có `check_ready()` chuyển tiếp.
- `FallbackVisionExtractor(primary, local, on_fallback=None)`, `FallbackChatLLM(...)`, với `on_fallback: Callable[[str], None] | None`.
- `build_vision_extractor`, `build_chat_llm`, `build_claim_auditor` nhận thêm tham số **bắt buộc** `metrics: LlmMetrics`: quên truyền thì mypy báo lỗi.

| Số liệu | Nhãn | Chuỗi tạo sẵn |
| --- | --- | --- |
| `ai_llm_request_duration_seconds` (histogram, mốc 1, 2, 5, 10, 20, 30, 60, 90, 120, 300, 600, 900, 1200) | `operation`, `provider`, `outcome` | 20 |
| `ai_llm_fallbacks_total` | `operation`, `reason` | 10 |
| `ai_llm_tokens_total` | `operation`, `provider`, `kind` = `input`, `output` | 8 |

- [ ] **Bước 1: `test_metrics.py` và `test_metered.py` trước** (registry riêng, `delegate` giả, đồng hồ giả)

  | Test | Khẳng định |
  | --- | --- |
  | `test_every_series_exists_at_zero` | Ngay sau constructor có đúng 20 + 10 + 8 tổ hợp nhãn, đều bằng 0 |
  | `test_returns_same_result_and_records_it` (vision, chat) | Kết quả là **cùng đối tượng**; `ok` tăng 1; tổng thời gian đúng 7 giây theo đồng hồ giả; token cộng đúng |
  | `test_reraises_same_error` (tham số hóa: unavailable, unparseable, `RuntimeError`) | `is` lỗi gốc; đúng nhãn `unavailable` / `unparseable` / `error`; lỗi `unparseable` có `usage` thì token vẫn được cộng |
  | `test_records_call_cancelled_by_deadline` | `delegate` ngủ 30 giây trong `asyncio.timeout(0.01)`: người gọi nhận `TimeoutError`, `cancelled` tăng 1, các nhãn khác bằng 0 |
  | `test_metric_failure_keeps_result` và `..._keeps_original_error` | Histogram ném lỗi khi ghi: vẫn nhận đúng kết quả, hoặc đúng lỗi gốc; log chỉ có loại lỗi |
  | `test_forwards_readiness_check` | `check_ready()` của `delegate` được gọi đúng một lần, `OllamaModelRejected` đi xuyên qua; `delegate` không có hàm đó thì không lỗi |

  Expected: FAIL, chưa có module.
- [ ] **Bước 2: hiện thực** `metrics.py`, `metered.py`. Phần đo dùng `try / except / finally` và bắt riêng `asyncio.CancelledError`. Docstring ghi lý do của `cancelled` và của việc nuốt lỗi ghi số liệu. Expected: PASS.
- [ ] **Bước 3: test chuỗi dự phòng trước**, thêm vào hai file có sẵn: `test_reports_fallback_reason` (mỗi lý do trong `_FALLBACK_REASONS` và `NOT_SYNTHETIC`), `test_reports_fallback_even_when_local_fails`, `test_does_not_report_when_primary_answers`, `test_does_not_report_when_only_local_is_configured`, `test_reasons_match_the_closed_set` (mọi giá trị của `_FALLBACK_REASONS` nằm trong `FALLBACK_REASONS`). Expected: FAIL.
- [ ] **Bước 4: hiện thực** `on_fallback`, gọi trước khi gọi model local.
- [ ] **Bước 5: nối dây ở `factory.py`**, test trước trong `test_factory.py`:
  - `test_builds_metered_adapters`: `_primary` và `_local` của cả hai chuỗi là lớp bọc với đúng `provider` (sửa `test_chat_gemini_provider_builds_fallback_chain_with_primary` vì `_primary` không còn là `GeminiChatLLM` trần).
  - `test_rejected_model_still_blocks_startup`: Ollama giả báo `capabilities: ["thinking"]`, `check_ready()` của chuỗi dựng bằng factory ném `OllamaModelRejected`. Chạy cho vision và cho auditor.
- [ ] **Bước 6:** `uv run pytest tests/unit/infrastructure -q` và `uv run --group datagen mypy src evals tests/integration tests/evals`, chạy cùng lúc. Expected: xanh.
- [ ] **Bước 7: commit** `feat(ai): measure every model call and fallback`

### Task 3: `GET /metrics`

**Files:**

- Create: `UT/api/test_metrics.py`
- Modify: `SRC/main.py`, `contracts/openapi/ai-service.yaml` (cạnh `/health`, `security: []`, `text/plain`)

**Interfaces, Produces:** `app.state.llm_metrics: LlmMetrics` và registry tạo trong `create_app()`, nên `/metrics` trả lời được cả khi lifespan chưa chạy. Registry có thêm `ProcessCollector`, `PlatformCollector`, `GCCollector`.

- [ ] **Bước 1: test trước**

  | Test | Khẳng định |
  | --- | --- |
  | `test_metrics_needs_no_token` | 200 khi không có `Authorization`; `Content-Type` là `text/plain; version=1.0.0; charset=utf-8` (Prometheus 3 từ chối scrape nếu kiểu lạ); thân có `ai_llm_tokens_total{` |
  | `test_two_apps_do_not_share_metrics` | Hai lần `create_app()` không lỗi trùng tên; ghi ở ứng dụng này không hiện ở ứng dụng kia |
  | `test_model_call_shows_up_in_metrics` | Dựng extractor bằng `app.state.llm_metrics` với Ollama giả, đọc một ảnh: `/metrics` có `operation="vision",provider="ollama",outcome="ok"` bằng 1 |
  | `test_metrics_has_no_free_text_labels` | Mọi nhãn của `ai_*` nằm trong `operation, provider, outcome, reason, kind, le` |

  Expected: FAIL, 404.
- [ ] **Bước 2: hiện thực** route và truyền `metrics` vào `_build_extractor`, `_build_auditor`.
- [ ] **Bước 3:** thêm `/metrics` vào OpenAPI; `npx --yes @redocly/cli@1.25.0 lint contracts/openapi/ai-service.yaml`. Expected: không lỗi mới.
- [ ] **Bước 4: commit** `feat(ai): expose Prometheus metrics`

### Task 4: scrape, hợp đồng tên số liệu, dashboard, runbook

**Files:**

- Create: `UT/infrastructure/test_monitoring_contract.py`
- Modify: `O/check.py`, `O/prometheus/prometheus.yml`, `O/prometheus/tests/insurbank_test.yml`, `O/grafana/dashboards/claims.json`, `O/grafana/dashboards/README.md`, `RUN`, `.github/workflows/ai-ci.yml` (thêm `infra/observability/**` ở cả hai mục `paths`)

**Interfaces, Produces:**

- `OWNERS["ai_"] = ["ai"]`; `CONTRACT_TEST` thành bảng tên service → đường dẫn file test.
- `label_matchers(expr: str) -> set[tuple[str, str, str]]` trong `check.py`: (số liệu, nhãn, giá trị) của `=` và từng nhánh của `=~"a|b"`; bỏ qua `!=`, `!~`. Có doctest.

- [ ] **Bước 1: kiểm giả định trước khi viết tiếp** (cần Docker, chưa kiểm được lúc lập kế hoạch): chạy AI Service bằng lệnh trong README (uvicorn nghe ở `127.0.0.1`), thêm job `ai-service` → `host.docker.internal:8083`, xem `up{job="ai-service"}`. Bằng 1 thì giữ lệnh. Bằng 0 thì thêm `--host 0.0.0.0` vào lệnh chạy có giám sát trong README, như ba service Java đang làm. Trên Linux luôn cần `--host 0.0.0.0`; ghi một câu trong README.
- [ ] **Bước 2: test hợp đồng trước.** `OWNED_PREFIXES = ("ai_",)`; nạp `check.py` bằng `importlib` (không chép lại bộ đọc PromQL), rồi khẳng định: mọi tên `ai_*` trong rule và dashboard có ở `/metrics`; mọi giá trị nhãn được lọc theo có thật; danh sách tên đọc được chứa `ai_llm_request_duration_seconds_count` (để test không xanh vì đọc được rỗng). Expected: FAIL, dashboard chưa dùng số liệu `ai_*`.
- [ ] **Bước 3: bốn ô mới**, đặt dưới bốn ô cũ, cùng kiểu và màu. Tiêu đề dashboard thành `Claims & AI`. Cửa sổ 1 giờ vì lời gọi thưa và một lần OCR trên CPU có thể mất 10 phút.

  | Ô | Truy vấn |
  | --- | --- |
  | `Model calls by result (last hour)` | `sum by (operation, outcome) (increase(ai_llm_request_duration_seconds_count[1h]))` |
  | `Model response time, usable answers (p95, last hour)` | `histogram_quantile(0.95, sum by (le, operation, provider) (increase(ai_llm_request_duration_seconds_bucket{outcome="ok"}[1h])))` |
  | `Switched to the local model (last hour)` | `sum by (operation, reason) (increase(ai_llm_fallbacks_total[1h]))` |
  | `Tokens (last hour)` | `sum by (provider, kind) (increase(ai_llm_tokens_total[1h]))` |

  Tỉ lệ không đọc được (thiết kế 4.5) đọc từ ô đầu: số `unparseable` đặt cạnh số `ok`. Không vẽ phần trăm vì vài lời gọi mỗi giờ thì một lỗi đã là 100%. Mô tả ô ghi `cancelled` nghĩa là quá trần thời gian của bước thẩm định, và giới hạn `ok` ở trên.
- [ ] **Bước 4:** `prometheus.yml` thêm job `ai-service`, xóa dòng comment "chưa có /metrics"; thêm ca `promtool`: `up{job="ai-service"}` về 0 thì `ServiceDown` bật với `job="ai-service"`.
- [ ] **Bước 5: runbook.** `ServiceDown`: thêm địa chỉ `/health` của AI, và AI chết thì ảnh hưởng gì (hồ sơ mới nhận 503, thu phí không bị ảnh hưởng). `CircuitBreakerRejecting` và `ClaimSubmissionWaiting`: chỉ tới ô *Model calls by result* để phân biệt AI chết, model chậm và hết hạn mức Gemini. Đổi mọi chỗ ghi "dashboard Claims".
- [ ] **Bước 6: phá thử.** Đổi tạm tên counter token trong Python: Expected `test_monitoring_contract.py` đỏ. Đổi `outcome="ok"` trong dashboard thành `outcome="okay"`: Expected đỏ. Bỏ `"ai_"` khỏi `OWNERS`: Expected `check.py` mã 1. Hoàn nguyên.
- [ ] **Bước 7:** `make observability-test`; `MonitoringContractIT` của Payment và Policy (hai service cùng đọc dashboard). Expected: xanh.
- [ ] **Bước 8: commit** `feat(infra): scrape AI Service and add its panels to the Claims dashboard`

### Task 5: chạy thật, tài liệu, kiểm toàn bộ

**Files:**

- Create: `docs/images/dashboard-money-flow.png`, `docs/images/dashboard-claims-ai.png` (mỗi ảnh dưới 400 KB, chỉ có dữ liệu giả lập)
- Modify: `docs/evals/2026-12-observability-week11.md`, `docs/adr/0018-tested-alert-rules-and-committed-lag.md` (hợp đồng tên số liệu gồm cả Python; bỏ việc "PR 3" khỏi danh sách còn lại), `docs/architecture.md` mục 9, `README.md` (mục giám sát kèm hai ảnh), `AI/README.md`, `AI/CLAUDE.md`, `CLAUDE.md` (`/metrics` của AI, `OWNERS` có Python)

- [ ] **Bước 1: xin máy.** Ollama đọc ảnh cần nhiều RAM, nên hỏi Thien đóng ứng dụng trước khi chạy. Chỉ bật `ai-db`, `keycloak`, `prometheus`, `grafana` của Compose project `insurbank-demo-obs`. Dùng ảnh golden `SYNTHETIC` và `qwen3-vl:4b-instruct`. Không gửi gì ra ngoài: luôn đặt biến môi trường `GEMINI_API_KEY` rỗng, vì service tự đọc `.env` ở thư mục chạy và biến môi trường mới thắng được file đó.
- [ ] **Bước 2: chạy thật**

  | Tình huống | Cách tạo | Kỳ vọng |
  | --- | --- | --- |
  | Đọc một hóa đơn | Nộp một ảnh golden | `vision/ollama/ok` tăng 1; thời gian không dài hơn khoảng `created_at` → `completed_at` của `ocr_job` và ngắn hơn không quá 15 giây (hàng đợi trống; bảng không có cột lúc bắt đầu); có token vào và ra |
  | Máy đầy tải | Trong lúc trên đang chạy | `scrape_duration_seconds{job="ai-service"}` luôn dưới 14 giây; `ServiceDown` không bật |
  | Quá trần thẩm định | `CLAIM_AUDIT_TIMEOUT_SECONDS=5` | `chat/ollama/cancelled` tăng 1; kết quả là `MANUAL_REVIEW` |
  | Không có Gemini | `VISION_PROVIDER=gemini`, để trống khóa, ảnh `SYNTHETIC` | `ai_llm_fallbacks_total{reason="GEMINI_UNAVAILABLE"}` tăng 1; job vẫn được Ollama đọc |
  | Model không trả lời | `OLLAMA_BASE_URL` trỏ vào cổng không có ai nghe (không tắt Ollama của Thien) | `unavailable` tăng; job được hẹn thử lại |
  | AI chết | Dừng đúng tiến trình AI đã bật | `ServiceDown` với `job="ai-service"`; ghi thời gian phát hiện |

- [ ] **Bước 3:** mở cả hai dashboard, xem từng ô có dữ liệu và không chồng chữ, chụp hai ảnh ở mục Files. Kiểm ảnh không có tên người dùng hay đường dẫn máy.
- [ ] **Bước 4:** dừng đúng các tiến trình và container đã bật; ghi báo cáo, nêu rõ phần nào chưa chạy thật (Gemini với khóa thật).
- [ ] **Bước 5: tài liệu** ở mục Files.
- [ ] **Bước 6: kiểm toàn bộ.** Ba nhóm không phụ thuộc nhau chạy cùng lúc; hai bộ Maven chạy nối tiếp vì máy thiếu RAM.

  ```bash
  cd services/ai-intelligent-service && uv run ruff check . && uv run ruff format --check . && uv run --group datagen mypy src evals tests/integration tests/evals
  cd services/ai-intelligent-service && uv run pytest            # mốc trước khi sửa: 1072 đạt, 1 bỏ qua
  cd services/ai-intelligent-service && uv run pytest -m integration
  make observability-test
  mvn -B -f services/payment-service/pom.xml verify
  mvn -B -f services/policy-service/pom.xml verify
  ```

  Expected: tất cả xanh. Không cần `make e2e`: e2e dùng AI giả (`E2eAiStub`), và PR này không đổi API nghiệp vụ hay code Java.
- [ ] **Bước 7: commit** `docs(observability): record AI Service measurements and add dashboard screenshots`

## Sau Task 5

- Review toàn nhánh bằng một reviewer mới, đưa kèm mục "Trọng tâm review". Đây cũng là bước "người xem độc lập" của skill 100x.
- Hỏi Thien trước khi push và mở PR. Ghi chú phỏng vấn cho PR:
  - Vì sao đo ở lớp bọc quanh adapter mà không đo trong use case?
  - Vì sao lời gọi bị hủy phải có nhãn riêng?
  - Vì sao không cảnh báo theo tỉ lệ lỗi của LLM?

## Ngoài phạm vi PR 3

- CI tương thích Avro và build image bốn service: PR riêng, là phần 2 của tuần 11.
- Kubernetes: `/metrics` của AI không cần token nên NetworkPolicy phải chặn 8083 với bên ngoài.
- Cảnh báo riêng cho AI (hết hạn mức Gemini, model chậm): xem lại khi có lưu lượng thật.
