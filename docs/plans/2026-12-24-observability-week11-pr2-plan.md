# Kế hoạch triển khai PR 2: số liệu Java, cổng quản trị Gateway và ba cảnh báo còn lại

> **Cho agent thực thi:** BẮT BUỘC dùng sub-skill `superpowers:subagent-driven-development` hoặc `superpowers:executing-plans` để làm từng task. Các bước dùng checkbox (`- [ ]`).

**Mục tiêu:** khách bị trừ tiền sai, AI bị ngắt mạch hay hồ sơ bồi thường nằm chờ quá lâu đều bật cảnh báo; thời gian và kết quả gọi ngân hàng nhìn thấy được; số liệu của Gateway không còn mở trên cổng công khai.

**Kiến trúc:** Payment đo ngân hàng bằng một lớp bọc quanh `CoreBankPort` ở tầng adapter. Policy đưa ba circuit breaker vào `CircuitBreakerRegistry` rồi gắn bộ đo có sẵn của Resilience4j, thêm nhãn `attention` và một gauge tuổi hồ sơ. Mỗi task có rule thì đi trọn một lát: số liệu, rule, test `promtool`, mục runbook.

**Công nghệ:** Java 21, Spring Boot 3.5.7, Micrometer, Resilience4j 2.3.0 (`resilience4j-micrometer`), Spring Cloud Gateway WebFlux, JUnit 5 + AssertJ, Testcontainers; Prometheus 3.13, Grafana 13.4.

**Thiết kế (duyệt 24/12/2026):** [2026-12-24-observability-week11-design.md](2026-12-24-observability-week11-design.md), mục 4.3, 4.4, 4.5, 5. PR 1 đã vào `main` (`8bfa1ae`). PR 3 (AI Service) có kế hoạch riêng.

**Viết tắt:** `O` = `infra/observability`, `RULES` = `O/prometheus/rules/insurbank.yml`, `RTEST` = `O/prometheus/tests/insurbank_test.yml`, `RUN` = `docs/runbook-alerts.md`, `PAY` / `POL` / `GW` = `services/{payment-service,policy-service,api-gateway}`, `PM` / `PT` = `PAY/src/{main,test}/java/com/insurbank/payment`, `QM` / `QT` = `POL/src/{main,test}/java/com/insurbank/policy`.

## Ràng buộc chung

- Không migration mới, không đổi hợp đồng Avro hay OpenAPI, không đổi cấu hình breaker (cửa sổ 10, tối thiểu 5, ngưỡng 50%, mở 30 giây, nửa mở 2 lời gọi).
- Thư viện mới duy nhất: `io.github.resilience4j:resilience4j-micrometer:${resilience4j.version}` ở `POL`.
- Nhãn chỉ nhận giá trị từ tập đóng. Không có số hợp đồng, CIF, token tài khoản, `claimId`, mã số thuế, số hóa đơn trong nhãn, rule hay annotation.
- Counter mà rule hoặc dashboard dùng phải có mặt với giá trị 0 ngay khi khởi động.
- Tổng thời gian chờ của các gauge đọc DB trong một service phải nhỏ hơn `scrape_timeout` (14 giây) khi DB treo.
- Rule không dựa vào `for` dài khi một lần scrape hỏng làm điều kiện mất đi; trong `promtool`, scrape hỏng viết là `stale`.
- Rule mới phải có mục `## <TênCảnhBáo>` trong `RUN` cùng commit, nếu không `check.py` đỏ.
- Tên cảnh báo, `summary`, tiêu đề dashboard, README: tiếng Anh. Runbook, ADR, comment, Javadoc: tiếng Việt.
- `make observability-test` ở máy: đặt `COMPOSE_PROJECT_NAME=insurbank-demo-obs ENV_FILE=.env.example`. Không đụng project `insurbank` hay volume của Thien, không `down -v`.
- Chạy một phần IT: `mvn -B -f <pom> verify -Dtest=NoUnitTest -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='<Tên>'`.
- Commit theo Conventional Commits, kết thúc bằng dòng `Co-Authored-By` của phiên. Duyệt kế hoạch này là cho phép commit cục bộ. **Push và mở PR phải hỏi Thien riêng.**

## Trọng tâm review

Năm tình huống thiết kế ngụ ý nhưng bảng test ở mục 5 chưa nêu. Test nằm ở task sở hữu:

1. **Policy khởi động lại rồi nhận ngay một `PaymentSucceeded` thứ hai cho cùng kỳ:** counter đã bằng 1 ở lần đo đầu, `increase()` không thấy gì. Cảnh báo trừ tiền hai lần vẫn phải bật (Task 6).
2. **Cùng một pod chết rồi lên lại, counter từ 1 về đúng 1:** Prometheus không nhận ra là đã reset. Sự kiện mới vẫn phải được báo (Task 6).
3. **Rule dùng một số liệu mà không test nào nhận kiểm:** hiện tại bị bỏ qua im lặng. `make observability-test` phải đỏ (Task 1).
4. **Client có token hợp lệ gọi `/api/**` trên cổng 8084:** không được tới Policy hay Payment qua cổng quản trị (Task 2).
5. **AI sống lại nhưng chưa ai gọi:** breaker vẫn ghi `open` vì chỉ đổi trạng thái khi có lời gọi. Cảnh báo phải tắt (Task 4).

## Điểm lệch so với thiết kế (đã kiểm khi lập kế hoạch)

| Điểm | Lý do |
| --- | --- |
| `PaymentNeedsAttention` xét 1 giờ thay vì 10 phút | Cùng lý do đã chỉnh cho `OutboxEventFailed` ở PR 1: chưa ai được nhắn tin, người mở dashboard muộn vẫn phải thấy |
| Vế "pod mới" của cả hai rule trên dùng tuổi tiến trình (`process_start_time_seconds`) thay cho `unless ... offset 1h` | Counter đếm từ lúc tiến trình khởi động, nên tiến trình chưa đủ 1 giờ tuổi thì toàn bộ giá trị là mới. Dễ giải thích hơn, đúng cả ở tình huống 2, và đóng luôn hạn chế "báo trễ tới 1 giờ" đã ghi ở PR #51 |
| `policy.claim_submission.processed` cũng tạo sẵn bằng 0 | Dashboard Claims dùng counter này; hiện nó chỉ xuất hiện sau hồ sơ đầu tiên |
| `MockCoreBankAdapter` thôi là `@Component`, tạo trong `PaymentConfig` | Để chỉ có một bean `CoreBankPort` (bean đã bọc). Hai bean cùng kiểu thì `@MockitoSpyBean` và `SlowJobIsolationIT` phải đoán. Giống cách Policy tạo `AiServiceClient` |

**Spring Security ở cổng quản trị (thiết kế để ngỏ):** đã thử bằng IT tạm. `SecurityConfig` **có** áp dụng cho 8084 (`/actuator/env` bị chuyển sang đăng nhập); 8080 trả 404 cho mọi đường dẫn actuator; `/api/**` kèm token hợp lệ trên 8084 trả 404 và không tới service. Không phải thêm chuỗi bảo mật nào.

**Giới hạn biết trước:** ít lưu lượng thì `CircuitBreakerRejecting` có thể không bật dù AI đã chết, vì breaker cần 5 lời gọi mới mở. Một hồ sơ gặp AI chết hẳn thì `ClaimSubmissionWaiting` bật từ khoảng phút 31 tới khoảng phút 43, lúc đó hết 8 lần thử và hồ sơ chuyển `FAILED`. PR 3 thêm job scrape AI nên `ServiceDown` sẽ báo sau 1 phút.

---

Nhánh `feat/observability-java-metrics` đã tạo từ `origin/main`. Commit đầu tiên là kế hoạch này: `docs(plans): plan the Java metrics part of week 11`.

### Task 1: mọi số liệu trong rule và dashboard phải có test nhận kiểm

**Files:**

- Modify: `O/check.py`, `Makefile`

**Interfaces, Produces:**

- `metric_names(expr: str) -> set[str]`: tên số liệu trong một biểu thức PromQL, có doctest.
- `OWNERS: dict[str, list[str]]`: tiền tố (hoặc tên đầy đủ nếu không kết thúc bằng `_`) → các service có `MonitoringContractIT` phải kiểm; danh sách rỗng nghĩa là số liệu của Prometheus hoặc exporter. Ban đầu: `payment_` → payment, `policy_` → policy, `outbox_` → cả hai, `kafka_`, `up`, `ALERTS` → rỗng. Task 4 thêm `resilience4j_`, Task 6 thêm `process_`.

- [ ] **Bước 1: viết doctest của `metric_names` trước**

  ```python
  >>> sorted(metric_names('sum by (job) (increase(a_total{result="failed"}[1h])) > 0 or b_seconds != b_seconds'))
  ['a_total', 'b_seconds']
  >>> sorted(metric_names('max by (t, p) (last_over_time(c{topic=~".+[.]DLT"}[1h] offset 1h)) unless on () d'))
  ['c', 'd']
  ```

  Run: `python -m doctest infra/observability/check.py`. Expected: FAIL, `metric_names` chưa có.
- [ ] **Bước 2: hiện thực.** Bỏ lần lượt chuỗi trong nháy, `{...}`, `[...]`, danh sách nhãn sau `by|without|on|ignoring|group_left|group_right`; lấy các định danh không đứng ngay sau chữ số và không theo sau bởi `(`; bỏ từ khóa `and or unless offset bool by without on ignoring group_left group_right`. Expected của lệnh ở bước 1: không in gì, mã 0.
- [ ] **Bước 3: `check_owners(errors)`**, đọc `expr` của rule (cả dạng một dòng lẫn khối `|`) và của dashboard. Lỗi `metric <tên> has no owner in OWNERS` khi không khớp mục nào; lỗi `<file test> does not check "<tiền tố>"` khi file `MonitoringContractIT.java` của service sở hữu không chứa chuỗi `"<tiền tố>"`. Gọi trong `main()`; đổi dòng kết quả thành `dashboards, runbook and metric owners: OK`.
- [ ] **Bước 4:** `observability-test` trong `Makefile` chạy thêm `$(PYTHON) -m doctest infra/observability/check.py` trước `check.py`.
- [ ] **Bước 5: phá thử.** Đổi tạm `up == 0` thành `foo_total == 0`, chạy `check.py`: Expected mã 1, có `foo_total has no owner`. Bỏ `"payment_"` khỏi `OWNERS`: Expected mã 1. Hoàn nguyên, chạy `make observability-test`: Expected `OK` và `SUCCESS`.
- [ ] **Bước 6: commit** `test(observability): fail when no service checks a metric used by an alert or panel`

### Task 2: số liệu Gateway chuyển sang cổng 8084

**Files:**

- Modify: `GW/src/main/resources/application.yml`, `GW/Dockerfile` (`EXPOSE 8080 8084`), `O/prometheus/prometheus.yml` (target `host.docker.internal:8084`), `GW/README.md`, `GW/CLAUDE.md`, `infra/k8s/README.md` (probe của Gateway dùng 8084), `RUN` mục `ServiceDown` (địa chỉ health của Gateway)
- Test: `GW/src/test/java/com/insurbank/gateway/GatewayBffIT.java`

- [ ] **Bước 1: viết test trước.** `GatewayBffIT` thêm `@AutoConfigureObservability(tracing = false)` (thiếu nó thì `@SpringBootTest` tắt exporter và `/actuator/prometheus` luôn 404), `management.server.port` lấy từ `TestSocketUtils.findAvailableTcpPort()` trong `@DynamicPropertySource`. Dùng cổng cố định vì Spring Cloud Gateway so cổng của request với giá trị cấu hình; cổng 0 thì phép so này không giống production.

  | Test | Khẳng định |
  | --- | --- |
  | `shouldServeMetricsOnlyOnManagementPort` | Cổng chính: `/actuator/prometheus`, `/actuator/health`, `/actuator/info` đều 404. Cổng quản trị: `/actuator/prometheus` 200, thân có `jvm_memory_used_bytes` |
  | `shouldExposeHealthWithoutLogin` (sửa) | `/actuator/health` 200 ở cổng quản trị, không cần đăng nhập |
  | `shouldNotRouteApiThroughManagementPort` | `GET /api/policy/v1/x` với `KEYCLOAK.serviceToken(...)`: cổng chính 200 và `POLICY.received()` có 1; cổng quản trị 404 và `POLICY.received()` vẫn 1 |
  | `shouldKeepOtherActuatorEndpointsClosed` | `/actuator/env` ở cổng quản trị không phải 200 |

  Để thấy test đỏ, `application.yml` chưa đổi và chưa đăng ký `management.server.port`: Expected FAIL vì cổng chính trả 200 cho `/actuator/prometheus`.
- [ ] **Bước 2:** `application.yml` thêm `management.server.port: 8084`, comment lý do: Gateway là cửa ra Internet, số liệu không cần token nên không nằm trên cổng công khai; không gắn vào `127.0.0.1` vì Prometheus chạy trong container.
- [ ] **Bước 3:** Run `mvn -B -f services/api-gateway/pom.xml verify`. Expected: xanh toàn bộ.
- [ ] **Bước 4:** sửa target scrape, Dockerfile và tài liệu ở mục Files; chạy `make observability-test`. Expected: `SUCCESS`.
- [ ] **Bước 5: commit** `feat(gateway): serve actuator on a separate management port`

### Task 3: đo mọi lời gọi ngân hàng

**Files:**

- Create: `PM/adapter/out/bank/MeteredCoreBank.java`, `PT/adapter/out/bank/MeteredCoreBankTest.java`
- Modify: `PM/adapter/out/bank/MockCoreBankAdapter.java` (public, bỏ `@Component`/`@Profile`), `PM/config/PaymentConfig.java`, `PT/adapter/in/scheduling/SlowJobIsolationIT.java` (qualifier `coreBank`), `O/grafana/dashboards/money-flow.json`, `PAY/CLAUDE.md`, `PAY/README.md`

**Interfaces, Produces:**

- `public final class MeteredCoreBank implements CoreBankPort`, constructor `(CoreBankPort delegate, MeterRegistry meters)`.
- Bean duy nhất kiểu `CoreBankPort` tên `coreBank`, `@Profile({"local", "test"})`, trong `PaymentConfig`.
- Timer `payment.bank.calls{operation, outcome}` → `payment_bank_calls_seconds_{count,sum,max,bucket}`; mốc 50, 100, 250, 500 ms, 1, 2, 3, 5, 10 s.
- 18 tổ hợp tạo sẵn: `debit`, `credit` × (`approved`, `declined`, `unknown`, `error`); `inquire`, `inquire_credit` × (`approved`, `declined`, `in_progress`, `not_found`, `error`). `Credited` ghi là `approved`.

- [ ] **Bước 1: viết `MeteredCoreBankTest`** (`SimpleMeterRegistry`, `delegate` là mock)

  | Test | Khẳng định |
  | --- | --- |
  | `shouldReturnSameOutcomeAndCountIt` (tham số hóa đủ 14 nhánh có trả lời) | Kết quả là **cùng đối tượng** với `delegate` trả; đúng một timer có `count() == 1`, đúng hai nhãn |
  | `shouldRethrowSameExceptionAndCountError` (4 lệnh) | `isSameAs` exception gốc; `outcome="error"` tăng 1 |
  | `shouldKeepApprovedResultWhenRecordingFails` | `MeterRegistry` có timer ném lỗi khi `record`: `debit` vẫn trả đúng `Approved`, không ném |
  | `shouldKeepOriginalExceptionWhenRecordingFails` | Ngân hàng ném `X`, ghi số liệu cũng ném: người gọi nhận đúng `X` |
  | `shouldPassNullThroughAsUnknown` | `delegate` trả `null`: trả `null` (để `BankDebitStep` xử lý như hiện nay), đếm `unknown` |
  | `shouldRegisterEveryOutcomeAtZero` | Ngay sau constructor có đúng 18 timer, đều `count() == 0` |

  Expected: không biên dịch được vì chưa có lớp.
- [ ] **Bước 2: hiện thực.** Đo bằng `System.nanoTime()`. Phân loại bằng `switch` trên sealed interface, không có `default`: thêm loại kết quả mới thì không biên dịch được. Lỗi ghi số liệu: bắt `RuntimeException`, log WARN không kèm tham số lệnh. Javadoc ghi lý do phải nuốt: `BankDebitStep` coi mọi exception là `UNKNOWN`, nên lỗi ghi số liệu sau khi ngân hàng đã trừ tiền sẽ biến kết quả thành công thành không rõ.
- [ ] **Bước 3: nối dây** ở `PaymentConfig`. Run `mvn -B -f services/payment-service/pom.xml verify`. Expected: xanh; `SlowJobIsolationIT`, `PaymentReconciliationIT`, `DisbursementReconciliationIT`, `AutoDebitBankTimeoutIT` không phải đổi logic.
- [ ] **Bước 4: ba ô mới trong Money flow**

  | Ô | Truy vấn |
  | --- | --- |
  | `Bank calls by result (per 5 minutes)` | `sum by (operation, outcome) (increase(payment_bank_calls_seconds_count[5m]))` |
  | `Bank response time (p95)` | `histogram_quantile(0.95, sum by (le) (rate(payment_bank_calls_seconds_bucket{operation="debit"}[5m])))`, và `operation="credit"` |
  | `Bank response time (p99)` | như trên với `0.99` |

  Mô tả ô đầu ghi rõ: `unknown` và `error` đều là "chưa biết tiền đã đi chưa", hệ thống sẽ hỏi lại ngân hàng, không gửi lại lệnh.
- [ ] **Bước 5:** chạy `MonitoringContractIT` của Payment và `make observability-test`. Expected: xanh. Đổi tạm `operation="debit"` thành `"debits"`: Expected `MonitoringContractIT` đỏ; hoàn nguyên.
- [ ] **Bước 6: commit** `feat(payment): measure bank calls by operation and outcome`

### Task 4: circuit breaker có số liệu và cảnh báo `CircuitBreakerRejecting`

**Files:**

- Modify: `POL/pom.xml`, `QM/config/ClaimSubmissionConfig.java`, `QT/config/AiCircuitBreakerTest.java`, `QT/infrastructure/observability/MonitoringContractIT.java` (thêm `"resilience4j_"`), `O/check.py` (`OWNERS`), `RULES`, `RTEST`, `RUN`

**Interfaces, Produces:**

- Bean `CircuitBreakerRegistry circuitBreakers(Clock)`, bean `MeterBinder circuitBreakerMetrics(CircuitBreakerRegistry)` trả `TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(...)`. `aiServiceClient` và `paymentBehaviorClient` nhận registry thay cho `Clock`.
- `resilience4j_circuitbreaker_not_permitted_calls_total{name, kind="not_permitted"}`, `resilience4j_circuitbreaker_state{name, state}`, với `name` = `ai-service-ocr`, `ai-service-assess`, `payment-service`.

- [ ] **Bước 1: test Java trước**, trong `AiCircuitBreakerTest`: `shouldCountRejectedCallsPerBreaker`. Gắn bộ đo vào `SimpleMeterRegistry`, làm OCR lỗi 5 lần rồi gọi lần 6: counter `resilience4j.circuitbreaker.not.permitted.calls{name="ai-service-ocr"}` bằng 1, của `ai-service-assess` bằng 0. Expected: không biên dịch được.
- [ ] **Bước 2: hiện thực.** Expected: mọi test cũ của `AiCircuitBreakerTest` vẫn xanh, không đổi khẳng định nào.
- [ ] **Bước 3: test rule trước**

  | Ca | Số liệu (15 giây một mẫu) | Kỳ vọng |
  | --- | --- | --- |
  | Breaker OCR từ chối 3 lời gọi, breaker `payment-service` vẫn 0 | `0x8 3x40` | 2m45s chưa; 3m30s bật đúng một cảnh báo `name="ai-service-ocr"`; 9m tắt |
  | Đang báo thì hỏng một lần scrape | `0x8 3x6 stale 3x30` | Ngay lần hỏng và 1 phút sau vẫn bật |
  | Breaker ghi `open` suốt nhưng không ai gọi | `state{state="open"} 1x80`, counter `3x80` | Không bật |

  Expected: đỏ vì chưa có rule.
- [ ] **Bước 4: rule**

  | `expr` | `for` | `severity` | `summary` |
  | --- | --- | --- | --- |
  | `sum by (job, name) (increase(resilience4j_circuitbreaker_not_permitted_calls_total[5m])) > 0` | 1m | warning | `{{ $labels.job }} stopped calling {{ $labels.name }} after repeated failures` |

- [ ] **Bước 5: runbook.** Nghĩa của từng `name`: `ai-service-ocr` người nộp hồ sơ nhận 503; `ai-service-assess` thẩm định bị hoãn; `payment-service` hồ sơ vẫn đi tiếp nhưng thiếu dữ liệu hành vi giao dịch. Không được làm: khởi động lại Policy để "đóng" breaker khi hệ thống kia chưa sống; sửa hồ sơ `ASSESSING` bằng tay. Ghi giới hạn "cần 5 lời gọi mới mở".
- [ ] **Bước 6:** thêm tiền tố vào `MonitoringContractIT` và `OWNERS`; chạy `mvn -B -f services/policy-service/pom.xml verify` và `make observability-test`. Expected: xanh.
- [ ] **Bước 7: commit** `feat(policy): alert when a circuit breaker rejects calls`

### Task 5: tuổi hồ sơ chờ và cảnh báo `ClaimSubmissionWaiting`

**Files:**

- Create: `QM/infrastructure/observability/ClaimSubmissionMetrics.java`, `QT/infrastructure/observability/ClaimSubmissionMetricsIT.java`, `QT/adapter/in/scheduler/ClaimSubmissionJobTest.java`
- Modify: `QM/adapter/in/scheduler/ClaimSubmissionJob.java`, `QT/infrastructure/observability/MonitoringContractIT.java`, `RULES`, `RTEST`, `RUN`, `O/prometheus/prometheus.yml` (comment số gauge)

**Interfaces, Produces:**

- Gauge `policy.claim_submission.oldest.open.age`, `baseUnit("seconds")` → `policy_claim_submission_oldest_open_age_seconds`. Theo mẫu `StuckPaymentMetrics`: không có hồ sơ thì 0, DB lỗi thì `NaN`.
- `policy_claim_submission_processed_total{outcome}` có đủ 9 giá trị của `Outcome` bằng 0 khi khởi động.

- [ ] **Bước 1: `ClaimSubmissionMetricsIT`**: không có hồ sơ đang xử lý → 0; một `OCR_PENDING` tạo 40 phút trước và một `ASSESSING` tạo 5 phút trước → 2.400 giây (±5); hồ sơ `AWAITING_REVIEW` tạo hôm qua không được tính (chờ người duyệt không phải là kẹt). `EXPLAIN` với `enable_seqscan = off` dùng `ix_claim_submission_due`.
- [ ] **Bước 2: `ClaimSubmissionJobTest`**: ngay sau constructor đủ 9 counter bằng 0; một lượt `WAITING_FOR_OCR` chỉ tăng đúng counter đó.
- [ ] **Bước 3: hiện thực.** Truy vấn `SELECT min(created_at) FROM policy.claim_submission WHERE status IN ('OCR_PENDING', 'ASSESSING')`. Tính từ `created_at`, không phải `updated_at`: mỗi lần thử lại đều đổi `updated_at`, tuổi sẽ không bao giờ lớn.
- [ ] **Bước 4: `MonitoringContractIT`.** Bật `insurbank.claim-submission.enabled=true` với `initial-delay-ms=3600000` (job có mặt nhưng không chạy). Test DB treo khẳng định thêm gauge mới là `NaN`, và đổi giới hạn từ 1,5 × `connection-timeout` sang `MonitoringFiles.scrapeTimeout()` như Payment, vì giờ có hai gauge nối tiếp.
- [ ] **Bước 5: test rule trước**

  | Ca | Số liệu | Kỳ vọng |
  | --- | --- | --- |
  | Lượt OCR chậm nhất từng đo (569 giây) | `0+15x38 0x20` | Không bật |
  | AI chết hẳn, một hồ sơ thử đủ 8 lần rồi `FAILED` ở phút 43 | `0+15x171 0x20` | 30m chưa; 32m bật, `summary` có `32m 0s`; 45m tắt |
  | Gauge mới là `NaN` | `0x4 NaNx20` | `BusinessMetricUnreadable` bật, `ClaimSubmissionWaiting` không |

- [ ] **Bước 6: rule**

  | `expr` | `for` | `severity` | `summary` |
  | --- | --- | --- | --- |
  | `max by (job) (policy_claim_submission_oldest_open_age_seconds) > 1800` | 1m | warning | `The oldest open claim has waited {{ $value \| humanizeDuration }}` |

  Thêm gauge mới vào biểu thức `BusinessMetricUnreadable`.
- [ ] **Bước 7: runbook.** Câu SQL xem hồ sơ (`claim_id`, `status`, `attempts`, `next_attempt_at`, `lease_until`). `attempts` tăng là AI hoặc Payment không trả lời; không tăng mà vẫn `OCR_PENDING` là OCR đang chạy hoặc hàng đợi OCR dài. Cảnh báo tắt **không** có nghĩa là hồ sơ đã xong: sau 8 lần thử hồ sơ thành `FAILED`, người nộp phải nộp lại. Không được làm: sửa `status` hay `lease_token` bằng tay.
- [ ] **Bước 8:** `mvn ... verify` của Policy và `make observability-test`. Expected: xanh.
- [ ] **Bước 9: commit** `feat(policy): alert when a claim waits too long`

### Task 6: tiền cần người xử lý, cảnh báo `PaymentNeedsAttention`

**Files:**

- Modify: `QM/adapter/in/messaging/PaymentResultConsumer.java`, `QT/adapter/in/messaging/PaymentResultConsumerTest.java`, hai `MonitoringContractIT` (thêm `"process_"`), `O/check.py`, `RULES`, `RTEST`, `RUN`, `O/grafana/dashboards/money-flow.json`, `docs/adr/0014-premium-retry-grace-and-lapse.md` (mục "Việc kèm theo": đã có cảnh báo)

**Interfaces, Produces:**

- `policy_payment_results_total{event, outcome, attention}`: 2 sự kiện × 10 outcome, tạo sẵn bằng 0; `attention` = `String.valueOf(outcome.needsAttention())`.

- [ ] **Bước 1: test Java trước**, trong `PaymentResultConsumerTest`: `shouldRegisterEveryResultAtZero` (20 counter, `attention` khớp `needsAttention()` cho từng outcome) và `shouldCountDoublePaymentAsAttention` (use case giả trả `DOUBLE_PAYMENT_DETECTED` → counter `attention="true"` bằng 1, tổng các counter khác bằng 0). Expected: FAIL.
- [ ] **Bước 2: hiện thực.** Expected: PASS.
- [ ] **Bước 3: test rule trước**, một phút một mẫu; viết cho cả `PaymentNeedsAttention` lẫn `OutboxEventFailed`

  | Ca | Counter / `process_start_time_seconds` | Kỳ vọng |
  | --- | --- | --- |
  | Tiến trình cũ, trừ hai lần ở phút 6; `attention="false"` tăng đều | `0x5 1x180` / `-7200x185` | 5m chưa; 6m bật với `outcome="DOUBLE_PAYMENT_DETECTED"`; 2h tắt |
  | Pod mới, counter đã bằng 1 ở lần đo đầu | `_x8 1x90` / `_x8 480x90` | 9m bật; 1h20m tắt |
  | Cùng pod khởi động lại ở phút 35, counter từ 1 về đúng 1 | `0x5 1x120` / `-7200x34 2100x90` | 1h20m vẫn bật; 1h40m tắt |

  Hai ca cũ của `OutboxEventFailed` thêm chuỗi `process_start_time_seconds`. Expected: ca thứ ba của `OutboxEventFailed` đỏ với rule hiện tại.
- [ ] **Bước 4: rule.** Cả hai rule cùng một dạng, không có `for`:

  ```promql
  sum by (job, outcome) (increase(policy_payment_results_total{attention="true"}[1h])) > 0
  or
  sum by (job, outcome) (
    policy_payment_results_total{attention="true"}
    and on (job, instance) (time() - process_start_time_seconds < 3600)
  ) > 0
  ```

  `PaymentNeedsAttention`: critical, `summary` = `Customer money needs a manual decision: {{ $labels.outcome }}`. `OutboxEventFailed` giữ nguyên nhãn và `summary`. Expected: xanh.
- [ ] **Bước 5: runbook.** Việc cần làm cho từng outcome: `DOUBLE_PAYMENT_DETECTED` và `PAID_ON_CANCELLED_INSTALLMENT` hoàn tiền, `PAID_ON_INACTIVE_POLICY` quyết định khôi phục hợp đồng hay hoàn tiền (ADR-0014, Q3). Tìm theo log của Policy ("cần vận hành xử lý", có `eventId`), rồi `SELECT ... FROM payment.outbox_event WHERE id = '<eventId>'` ra payment; chạy thử câu SQL trên DB demo trước khi ghi. Ghi giới hạn: pod chết giữa lúc commit và lúc tăng counter thì cảnh báo không bật, dòng log ERROR/WARN vẫn có. Không được làm: sửa kỳ phí về trạng thái chưa trả, hoàn tiền khi chưa đối chiếu sổ cái ngân hàng.
- [ ] **Bước 6: ô mới trong Money flow** `Payments that need a person (last hour)` (stat): `sum by (outcome) (increase(policy_payment_results_total{attention="true"}[1h]))`.
- [ ] **Bước 7:** thêm `"process_"` vào hai `MonitoringContractIT` và `OWNERS`; chạy `verify` của Payment, của Policy và `make observability-test`. Expected: xanh.
- [ ] **Bước 8: commit** `feat(policy): alert when collected money needs a manual decision`

### Task 7: dashboard Claims

**Files:**

- Create: `O/grafana/dashboards/claims.json` (`uid` `insurbank-claims`, tiêu đề `Claims`)
- Modify: `O/grafana/dashboards/README.md`

- [ ] **Bước 1: bốn ô**, cùng kiểu, màu và `datasource` với Money flow

  | Ô | Truy vấn |
  | --- | --- |
  | `Oldest open claim` (vạch ngưỡng 30 phút) | `max(policy_claim_submission_oldest_open_age_seconds)` |
  | `Claim processing results (per 5 minutes)` | `sum by (outcome) (increase(policy_claim_submission_processed_total{outcome!="WAITING_FOR_OCR"}[5m]))` |
  | `Circuit breaker state` (state-timeline: 0 closed, 1 half open, 2 open) | `sum by (name) (resilience4j_circuitbreaker_state{state="open"}) * 2 + sum by (name) (resilience4j_circuitbreaker_state{state="half_open"})` |
  | `Calls rejected by a circuit breaker (per 5 minutes)` | `sum by (name) (increase(resilience4j_circuitbreaker_not_permitted_calls_total[5m]))` |

  Mô tả ô trạng thái ghi rõ: breaker chỉ rời `open` khi có lời gọi tiếp theo, nên `open` kéo dài mà không có lời gọi bị từ chối là bình thường.
- [ ] **Bước 2:** `make observability-test` và `MonitoringContractIT` của Policy. Expected: xanh.
- [ ] **Bước 3: commit** `feat(infra): add the Claims dashboard`

### Task 8: chạy thật, tài liệu, kiểm toàn bộ

**Files:**

- Modify: `docs/evals/2026-12-observability-week11.md`, `docs/adr/0018-tested-alert-rules-and-committed-lag.md` (hệ quả: chủ sở hữu số liệu, tuổi tiến trình), `docs/architecture.md` mục 9, `README.md`, `POL/README.md`, `POL/CLAUDE.md`, `CLAUDE.md` (cổng 8084, `OWNERS`)

- [ ] **Bước 1: chạy thật** Payment, Policy, Gateway bằng jar với Compose project `insurbank-demo-obs`, AI tắt. Ghi thời gian từ lúc gây lỗi tới lúc cảnh báo bật.

  | Tình huống | Cách tạo | Kỳ vọng |
  | --- | --- | --- |
  | Gateway | `curl` hai cổng | 8080 trả 404, 8084 trả số liệu, job `api-gateway` là `up` |
  | Thu phí bình thường | Một kỳ đến hạn | `payment_bank_calls_seconds_count{operation="debit",outcome="approved"}` tăng 1, ô p95 có giá trị |
  | AI chết | Chèn 6 hồ sơ `OCR_PENDING` giả lập vào `policy_db` demo | `CircuitBreakerRejecting` cho `ai-service-ocr` |
  | Trừ hai lần | Chèn vào outbox của Payment một `PaymentSucceeded` khác `paymentId` cho kỳ đã trả | `PaymentNeedsAttention`, không trừ thêm tiền |
  | Hồ sơ chờ lâu | Một hồ sơ có `created_at` 31 phút trước, chưa tới hẹn | `ClaimSubmissionWaiting` sau khoảng 1 phút |
  | DB Policy treo | `docker pause` container DB demo | `BusinessMetricUnreadable`, **không** `ServiceDown`; scrape dưới 14 giây |

- [ ] **Bước 2:** mở hai dashboard, xem từng ô có dữ liệu và không chồng chữ; chụp ảnh vào scratchpad cho README tuần 12.
- [ ] **Bước 3:** dừng đúng các tiến trình và container đã chạy; ghi báo cáo, nêu rõ phần nào chỉ có test `promtool`.
- [ ] **Bước 4: phá thử rule** bằng cách của PR 1: đổi ngưỡng, bỏ vế tuổi tiến trình, đổi `attention="true"`, bỏ gauge khỏi `BusinessMetricUnreadable`. Expected: mỗi lần phá có ít nhất một test đỏ.
- [ ] **Bước 5: tài liệu** ở mục Files.
- [ ] **Bước 6: kiểm toàn bộ**

  ```bash
  make observability-test
  mvn -B -f services/payment-service/pom.xml verify
  mvn -B -f services/policy-service/pom.xml verify
  mvn -B -f services/api-gateway/pom.xml verify
  make e2e
  ```

  Expected: tất cả xanh. `make e2e` bắt buộc vì đã đổi cách tạo client AI/Payment và bean ngân hàng.
- [ ] **Bước 7: commit** `docs(observability): record detection times for claim and payment alerts`

## Sau Task 8

- Review toàn nhánh bằng một reviewer mới, đưa kèm mục "Trọng tâm review".
- Hỏi Thien trước khi push và mở PR. Ghi chú phỏng vấn cho PR: vì sao lớp đo phải nuốt lỗi của chính nó; vì sao cảnh báo theo lời gọi bị từ chối thay vì trạng thái breaker; vì sao actuator của Gateway nằm ở cổng khác.

## Ngoài phạm vi PR 2

- PR 3: `/metrics` của AI Service, job scrape AI, phần AI trong dashboard (đổi tên thành `Claims & AI`), ảnh và README.
- Kubernetes: probe readiness/liveness của Gateway trên 8084 (hiện chưa bật nhóm probe ở local), NetworkPolicy chặn 8084.
- Alertmanager; nhịp tắt 15 giây của `OutboxEventFailed`, `PaymentNeedsAttention`, `DeadLetterReceived` khi hỏng một lần scrape; ô *Firing alerts* gộp các cảnh báo cùng tên.
