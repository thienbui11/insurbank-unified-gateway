# Kế hoạch triển khai: lần vết một giao dịch qua mọi service

> **Cho agent thực thi:** BẮT BUỘC dùng sub-skill `superpowers:subagent-driven-development` hoặc `superpowers:executing-plans` để làm từng task. Các bước dùng checkbox (`- [ ]`).

**Mục tiêu:** gõ mã hồ sơ hoặc mở một kỳ phí trong Jaeger là thấy từng đoạn mất bao lâu, ở service nào, mà không mở log.

**Kiến trúc:** mã vết (`traceparent`) được lưu cạnh việc được giao qua DB (outbox, hồ sơ, job đọc ảnh), rồi người nhặt việc nối tiếp. Mỗi service Java có một lớp `Traces` là chỗ duy nhất chạm vào thư viện lần vết và không bao giờ ném lỗi ra ngoài. Một bộ lọc theo danh sách cho phép đứng ngay trước bộ gửi.

**Công nghệ:** Micrometer Tracing + bridge OpenTelemetry 1.69.1 (Java), OpenTelemetry SDK khớp bản `opentelemetry-api` trong `uv.lock` (Python), OTLP/HTTP, Jaeger 2.23.0.

**Trạng thái:** Thien duyệt ngày 01/01/2027, làm trong một phiên với một reviewer độc lập cuối mỗi PR.

**Thiết kế (duyệt 01/01/2027):** [2027-01-01-end-to-end-tracing-design.md](2027-01-01-end-to-end-tracing-design.md).

**Chia ba PR:**

| PR | Nhánh | Nội dung | Tách từ |
| --- | --- | --- | --- |
| 1 | `feat/end-to-end-tracing` | Policy, Payment, Jaeger, E2E (Task 1 đến 7) | `main`, gộp `origin/main` trước khi viết code |
| 2 | `feat/claim-job-tracing` | Job hồ sơ, AI Service (Task 8 đến 12) | `main` sau khi PR 1 đã merge |
| 3 | `feat/gateway-tracing` | Gateway, chạy thật, ảnh (Task 13, 14) | `main` sau khi PR 2 đã merge |

## Ràng buộc chung

- Lỗi của việc lần vết không được đổi kết quả nghiệp vụ, không được chạy một việc hai lần.
- Thẻ được phép ra ngoài, đúng danh sách này: `method`, `uri`, `status`, `outcome`, `exception`, `messaging.source.name`, `messaging.kafka.consumer.group`, `messaging.kafka.source.partition`, `messaging.kafka.message.offset`, `event.type`, `attempts`, `correlation_id`, `installment_id`, `ocr.job_id`. Gateway thêm `http.method`, `http.status_code`, `spring.cloud.gateway.route.id`. AI thêm `model`, `input_tokens`, `output_tokens`.
- Không thẻ nào là số tài khoản, `customer_ref`, số tiền, số hóa đơn, thông điệp lỗi.
- Không khai `management.otlp.tracing.endpoint` trong `application.yml`, kể cả rỗng. Không biến môi trường nào thành bắt buộc.
- Không sửa `SecurityConfig`, hợp đồng Avro, OpenAPI, migration đã có trên `main`.
- `KafkaConsumerConfig` vẫn chỉ có một bean `ContainerCustomizer`. `domain` không đổi.
- Comment, tên hiển thị của test: tiếng Việt. README, commit message: tiếng Anh.
- Chỉ dùng project Compose `insurbank-demo-web`. Không `down -v`. Không in mật khẩu demo.
- Duyệt kế hoạch này là cho phép commit ở máy. **Tải thêm, push, mở PR và merge phải hỏi Thien riêng.**

## Trọng tâm review

1. **Cờ của mã vết không phải lúc nào cũng là `01`.** Bản thư viện đang dùng sinh `-03` (đã thử). Kiểm định dạng mà chỉ nhận `00`, `01` thì mọi vết đứt ở chỗ nối mà không báo lỗi (Task 2, 10).
2. **Việc nền ném lỗi thật trong lúc thư viện lần vết cũng hỏng:** việc chạy đúng một lần, lỗi gốc nguyên vẹn (Task 2, 9).
3. **Consumer lỗi, Kafka giao lại:** mọi lần thử nằm trong một vết, lỗi chỉ còn tên loại (Task 4).
4. **Transaction quay lui sau khi đã mở vết:** không được có span nào nói rằng sự kiện đã gửi (Task 3).
5. **Sáu request cùng khóa nộp một hồ sơ:** job đọc ảnh có thể mang mã hồ sơ của request thua. Phải lần sang được bằng `ocr.job_id` (Task 9, 12).

## Điểm khác so với thiết kế

| Điểm | Lý do |
| --- | --- |
| Sau PR 2, vết hồ sơ chỉ hiện nếu bên gọi gửi `traceparent`. Dùng được trên trang web từ PR 3 | Chỉ Gateway và outbox được mở vết (thiết kế mục 6). Bảng mục 13 của thiết kế viết chưa rõ chỗ này. E2E đóng vai Gateway nên vẫn kiểm được ở PR 2 |
| Tắt việc gửi lại của bộ gửi vết, timeout 2 giây | Mặc định thử lại nhiều lần có giãn cách; Jaeger chết thì lúc tắt pod phải chờ hết các lần đó |
| Lỗi thành thẻ `exception` với tên ngắn của lớp | Micrometer đã dùng đúng thẻ này cho request HTTP |
| Tắt phần tự đo của Spring Security bằng bean `SecurityObservationSettings`, đặt cạnh phần lần vết | Nếu không, mỗi request kèm nhiều thanh về bộ lọc bảo mật. Không đụng `SecurityConfig` |
| AI Service tự viết một middleware thay vì thêm gói instrumentation của FastAPI | Cần đúng hai endpoint; bớt ba gói phải theo dõi lỗ hổng |
| Vết mở trong transaction bị quay lui để lại một thanh `PremiumDue` đơn độc | Bỏ nó cần thêm móc vào transaction. Thanh đó không có `outbox` ở dưới nên không gây hiểu là đã gửi |

Đã thử trước bằng chương trình nháp với đúng thư viện của dự án: lượt quét rỗng không xuất gì; span `PRODUCER` mở được vết mới ngay trong một job không được ghi; span bắt đầu được từ quá khứ; bộ lọc bỏ hết URL đầy đủ, thông điệp lỗi và stack trace; Gateway bỏ được mã vết từ ngoài, `GET` ra cờ `-00`, cổng quản trị không sinh vết.

---

## PR 1: Policy và Payment

Đường dẫn ngắn: `P/` = `services/policy-service/src/main/java/com/insurbank/policy/`, `Y/` = `services/payment-service/src/main/java/com/insurbank/payment/`; `PT/`, `YT/` là thư mục test tương ứng. Hai service giữ hai bản giống nhau của gói `infrastructure.tracing`, như `OutboxRelay`; test của gói cũng vậy.

**Trước khi bắt đầu:** Thien đồng ý tải (bảng mục 11 của thiết kế) → `git merge origin/main` → đổi dòng trạng thái của kế hoạch này. Kiểm số ADR kế tiếp trên `main`, vì một phiên khác đang làm việc ở Policy và Payment.

### Task 1: Bộ gửi, bộ lấy mẫu, bộ lọc

**Files:**
- Tạo ở cả hai service: `infrastructure/tracing/{package-info,TracingConfig,EventRootSampler,AllowlistedSpanExporter}.java`
- Sửa: `services/{policy,payment}-service/pom.xml`, `src/main/resources/application.yml`
- Test: `infrastructure/tracing/{EventRootSamplerTest,AllowlistedSpanExporterTest,TracingConfigTest}.java`

**Interfaces, Produces:**
- `final class EventRootSampler implements Sampler`; bean `Sampler otelSampler()` = `Sampler.parentBased(new EventRootSampler())`
- `final class AllowlistedSpanExporter implements SpanExporter`, constructor `(SpanExporter delegate)`, hằng `static final Set<String> ALLOWED_TAGS`
- bean `SpanExporters spanExporters(ObjectProvider<SpanExporter>)` bọc mọi exporter; bean `OtlpHttpSpanExporterBuilderCustomizer` đặt `setRetryPolicy(null)`; bean `SecurityObservationSettings.noObservations()`

- [ ] **Bước 1: Test đỏ**

| Test | Khẳng định |
| --- | --- |
| `EventRootSamplerTest.shouldSampleOnlyProducerRoots` | `PRODUCER` không cha → `RECORD_AND_SAMPLE`; `SERVER`, `CLIENT`, `INTERNAL`, `CONSUMER` không cha → `DROP` |
| `…shouldFollowRemoteParent` | cha `-01` → lấy mọi loại; cha `-00` → bỏ cả `PRODUCER` |
| `AllowlistedSpanExporterTest.shouldDropFullUrlAndAccountRef` | span có `http.url=http://h/v1/accounts/ACCTKN-1/behavior-features` và `uri=/v1/accounts/{accountRef}/behavior-features` → chỉ còn `uri` |
| `…shouldReduceErrorToExceptionName` | `span.recordException(new IllegalStateException("STK 0123"))` cùng `setStatus(ERROR, "STK 0123")` → `exception=IllegalStateException`, mô tả trạng thái rỗng, không còn event; trạng thái vẫn `ERROR` |
| `TracingConfigTest.shouldNotCreateExporterWithoutEndpoint` | `ApplicationContextRunner` không có endpoint → không có bean `OtlpHttpSpanExporter` |
| `…shouldPostSpansToConfiguredEndpoint` | `HttpServer` của JDK làm nơi nhận → nhận `POST /v1/traces`; body có `event.type`, không có giá trị của một thẻ lạ `secret` |
| `…shouldCloseQuicklyWhenEndpointIsDead` | endpoint ở cổng đã đóng, tạo 10 span rồi đóng context → xong trong 5 giây |

- [ ] **Bước 2:** chạy `mvn -f services/policy-service/pom.xml test -Dtest='EventRootSamplerTest,AllowlistedSpanExporterTest,TracingConfigTest'`. Kỳ vọng: lỗi biên dịch vì chưa có lớp.
- [ ] **Bước 3: Hiện thực.** `pom.xml`: `io.opentelemetry:opentelemetry-exporter-otlp` loại trừ `opentelemetry-exporter-sender-okhttp`, thêm `opentelemetry-exporter-sender-jdk` (bản do `opentelemetry.version` ghim). `application.yml`: bỏ `management.tracing.sampling.probability`, thêm `management.otlp.tracing.timeout: 2s` và `connect-timeout: 1s`. `AllowlistedSpanExporter` dựa trên `DelegatingSpanData`. Nếu `shouldPostSpansToConfiguredEndpoint` không đạt với bộ gửi của JDK thì dùng OkHttp và ghi lý do vào ADR.
- [ ] **Bước 4:** chạy lại lệnh bước 2 cho cả hai service. Kỳ vọng: xanh. Chạy `mvn dependency:tree -Dincludes=com.squareup.okhttp3,org.jetbrains.kotlin`; so với `main`, không có thêm mục nào.
- [ ] **Bước 5:** commit `feat(tracing): export sampled spans through an allowlist`.

### Task 2: Lớp `Traces`

**Files:** tạo `infrastructure/tracing/{Traces,CorrelationSpanProcessor}.java` ở hai service; test `TracesTest.java`, lớp hỗ trợ test `support/{BrokenTracer,CollectedSpans}.java`.

**Interfaces, Produces:**

```java
public final class Traces {                                   // @Component
    public Traces(Tracer tracer, Propagator propagator, Clock clock)
    /** Mã vết của span hiện tại, kể cả khi không được ghi; rỗng nếu không có span. */
    public Optional<String> current();
    /** Mã vết để lưu cạnh sự kiện. Không có vết đang được ghi thì mở một span gốc PRODUCER. */
    public Optional<String> forEvent(String eventType, Map<String, String> tags);
    /** Span nối tiếp mã đã lưu, bắt đầu từ {@code startedAt}. Mã thiếu hay hỏng: không mở gì, traceparent rỗng. */
    public PendingSpan resume(String stored, String name, Span.Kind kind, Instant startedAt);
    /** Ghi một việc vừa xong làm con của span hiện tại; bỏ qua nếu không có vết đang được ghi. */
    public void finished(String name, Duration took, Map<String, String> tags);
    public void tag(String key, String value);
    /** MDC {@code correlation_id} và cùng thẻ đó trên span hiện tại. */
    public MDC.MDCCloseable correlate(String correlationId);

    public interface PendingSpan {
        Optional<String> traceparent();
        void end(Map<String, String> tags);                   // không gọi thì span không được xuất
    }
}
```

- `CorrelationSpanProcessor implements SpanProcessor`: `onStart` chép `correlation_id` từ MDC vào span.
- `CollectedSpans implements SpanExporter` (test): gom span trong bộ nhớ, `List<SpanData> named(String name)`. Không thêm thư viện test.
- `BrokenTracer` (test): mọi phương thức của `Tracer` ném `IllegalStateException`.

- [ ] **Bước 1: Test đỏ** trong `TracesTest`

| Test | Khẳng định |
| --- | --- |
| `shouldOpenOneRootPerEventOutsideAnyTrace` | trong một span không được ghi, hai lần `forEvent("PremiumDue", …)` → hai mã vết khác nhau, hai span gốc tên `PremiumDue` |
| `shouldReuseRecordedTraceForEvent` | trong một span đang được ghi → trả mã của span đó, không mở span mới |
| `shouldAcceptTraceparentWithRandomFlag` | `resume("00-…-03", …).end()` → span cùng mã vết |
| `shouldIgnoreMalformedStoredTraceparent` | `null`, `""`, `"rac"`, mã toàn số 0, chuỗi 300 ký tự → `traceparent()` rỗng, không span nào được xuất |
| `shouldNotExportUnendedSpan` | `resume` mà không `end` → không xuất |
| `shouldMeasureFromStoredStart` | `startedAt` lùi 5 giây → span dài ít nhất 5 giây |
| `shouldTagSpansStartedUnderCorrelationId` | `correlate("CLM-2026-1")` → thẻ có ở span hiện tại và ở span mở bên trong; ra ngoài thì MDC trống |
| `shouldSwallowEveryTracerFailure` | với `BrokenTracer`: mọi phương thức trả về bình thường; `correlate` vẫn đặt MDC |

- [ ] **Bước 2:** chạy `-Dtest=TracesTest`. Kỳ vọng: đỏ vì chưa có lớp.
- [ ] **Bước 3: Hiện thực.** Mẫu định dạng: `[0-9a-f]{2}-[0-9a-f]{32}-[0-9a-f]{16}-[0-9a-f]{2}`, và hai mã không toàn số 0. Phải kiểm trước khi gọi `Propagator.extract`: với mã hỏng, thư viện lặng lẽ mở một vết mới. Lỗi bị nuốt thì log `WARN` chỉ với tên lớp của exception.
- [ ] **Bước 4:** chạy lại ở hai service, kèm `-Dtest=ArchitectureTest`. Kỳ vọng: xanh.
- [ ] **Bước 5:** commit `feat(tracing): add a tracing helper that never fails its caller`.

### Task 3: Outbox và relay

**Files:** sửa `{P,Y}/infrastructure/outbox/{JdbcOutboxAdapter,OutboxRelay}.java`; test mới `infrastructure/outbox/JdbcOutboxAdapterTest.java`, `infrastructure/outbox/OutboxTracingIT.java` ở hai service.

**Interfaces:**
- Consumes: `Traces.forEvent`, `Traces.resume`.
- Produces: constructor `JdbcOutboxAdapter(JdbcTemplate, ObjectMapper, Traces)`; `OutboxRelay` nhận thêm `Traces` ngay trước `batchSize`; `OutboxRow` thêm `Instant createdAt`, `int attempts`; `InFlight` thêm `Traces.PendingSpan span`. Header Kafka `traceparent` là mã của span `outbox <eventType>`.

- [ ] **Bước 1: Test đỏ**

| Test | Khẳng định |
| --- | --- |
| `JdbcOutboxAdapterTest.shouldWriteEventWhenTracingIsBroken` | `BrokenTracer` → câu INSERT vẫn chạy, `headers` vẫn có `correlation_id` như trước |
| `OutboxTracingIT.shouldStoreTraceparentWithTheEvent` | `headers->>'traceparent'` khớp mẫu; span gốc mang `event.type`, `installment_id`, `correlation_id` |
| `…shouldSendTraceparentOfTheWaitInOutbox` | dòng có `created_at` lùi 5 giây → header Kafka cùng mã vết với giá trị lưu nhưng khác mã span; span `outbox …` dài ít nhất 5 giây, `attempts=1` |
| `…shouldSendEventWithMissingOrBrokenTraceparent` | `headers` là `{}`, `{"traceparent":"rac"}` → cả hai `SENT`, không có header `traceparent` |
| `…shouldNotReportFailedSendAsSent` | lần gửi đầu lỗi, lần sau được → đúng một span `outbox …`, `attempts=2` |
| `…shouldNotShowSentEventWhenTransactionRollsBack` | ghi sự kiện rồi quay lui → không có span `outbox …`, không có dòng outbox |
| `…shouldKeepSendingWhenTracingIsBroken` | relay với `BrokenTracer` → `SENT` |

`OutboxTracingIT` mang `@AutoConfigureObservability`, vì `@SpringBootTest` mặc định tắt lần vết.

- [ ] **Bước 2:** chạy `mvn -f services/<service>/pom.xml verify -Dit.test=OutboxTracingIT -Dtest=JdbcOutboxAdapterTest`. Kỳ vọng: đỏ vì header thiếu `traceparent`.
- [ ] **Bước 3: Hiện thực.** `CLAIM_BATCH` đọc thêm `created_at`, `attempts`. Span mở ngay trước `kafka.send`, chỉ `end` sau `MARK_SENT`, với thẻ `event.type`, `attempts` (số lần đã thử cộng 1), `correlation_id` lấy từ `headers`, `installment_id` lấy từ `premiumScheduleId` trong payload nếu có.
- [ ] **Bước 4:** chạy lại cùng `OutboxRelayIT`, `ProducerSchemaIT` (Payment), `PolicyKafkaIT`, `DuePremiumScanIT` (Policy). Kỳ vọng: xanh.
- [ ] **Bước 5:** commit `feat(tracing): carry the trace through the outbox`.

### Task 4: Kafka consumer, mã nghiệp vụ, log

**Files:** sửa `application.yml` của hai service; `Y/adapter/in/messaging/{PremiumDueConsumer,ClaimApprovedConsumer}.java`; `P/adapter/in/messaging/PaymentResultConsumer.java`; `Y/application/service/{RetryDisbursementService,ReconcileDisbursementsService}.java`. Test: `ConsumerTracingIT.java` ở hai service, `YT/application/service/DisbursementCorrelationTest.java`.

**Interfaces, Consumes:** `Traces.correlate(String)` thay cho `MDC.putCloseable` ở ba consumer. Hai service ở tầng application dùng `MDC.putCloseable("correlation_id", claimId)`, như `ProcessClaimSubmissionsService` đang làm.

- [ ] **Bước 1: Test đỏ**

| Test | Khẳng định |
| --- | --- |
| `ConsumerTracingIT.shouldContinueTraceFromKafkaHeader` | gửi kèm `traceparent` → span của consumer cùng mã vết, có `messaging.source.name`, `correlation_id`; sự kiện kết quả ở outbox cũng cùng mã vết |
| `…shouldKeepOneTraceAcrossRedelivery` | consumer lỗi rồi được giao lại → mọi span consumer cùng mã vết; span lỗi có `exception`, không có thông điệp |
| `…shouldPrintTraceAndBusinessIdsInLog` | `OutputCaptureExtension`: dòng log của use case chứa `trace=<mã>` và `corr=<mã>` |
| `DisbursementCorrelationTest.shouldRetryUnderClaimId` / `shouldReconcileUnderClaimId` | trong lúc gọi `CoreBankPort`, MDC `correlation_id` = `claimId`; xong thì trống |

- [ ] **Bước 2:** chạy các test trên. Kỳ vọng: đỏ.
- [ ] **Bước 3: Hiện thực.** `spring.kafka.listener.observation-enabled: true`. `logging.pattern.correlation: "[trace=%X{traceId:-} span=%X{spanId:-} corr=%X{correlation_id:-}] "`.
- [ ] **Bước 4:** chạy lại, rồi `mvn verify` cả hai service (chạy song song, ghi ra file). Kỳ vọng: xanh, gồm `PolicyKafkaIT.shouldRunKafkaListenersOnPlatformThreads`: bật đo listener không được đưa listener về luồng ảo.
- [ ] **Bước 5:** commit `feat(tracing): continue traces in consumers and print both ids in logs`.

### Task 5: Lời gọi ngân hàng

**Files:** sửa `Y/adapter/out/bank/MeteredCoreBank.java`, `Y/config/PaymentConfig.java:103`; test `YT/adapter/out/bank/MeteredCoreBankTest.java`, `YT/application/service/AutoDebitWithDeadTraceReceiverIT.java`.

**Interfaces, Consumes:** `Traces.finished`. **Produces:** `MeteredCoreBank(CoreBankPort, MeterRegistry, Traces)`; span `bank.debit`, `bank.credit`, `bank.inquire`, `bank.inquire_credit`, chỉ có thẻ `outcome`, cùng giá trị với số liệu đang có.

- [ ] **Bước 1: Test đỏ**

| Test | Khẳng định |
| --- | --- |
| `shouldRecordBankCallAsSpanOfCurrentTrace` | trong một vết đang được ghi → một span `bank.debit`, `outcome=approved`, thời lượng lớn hơn 0 |
| `shouldNotRecordSpanOutsideATrace` | ngoài vết (job đối soát) → không có span |
| `shouldKeepApprovedResultWhenTracingIsBroken`, `shouldKeepOriginalExceptionWhenTracingIsBroken` | `BrokenTracer` → cùng đối tượng kết quả, cùng exception gốc |
| `AutoDebitWithDeadTraceReceiverIT.shouldDebitOnceWhenTraceReceiverIsDown` | endpoint ở cổng đã đóng, 50 luồng cùng một sự kiện → đúng một payment `SUCCEEDED`, số dư trừ một lần, mọi luồng trả về |

- [ ] **Bước 2:** chạy. Kỳ vọng: đỏ vì constructor chưa có.
- [ ] **Bước 3: Hiện thực** trong khối đang nuốt lỗi của `record(...)`, sau khi đã có kết quả. Ghi số liệu và ghi span tách nhau: một cái hỏng không làm mất cái kia.
- [ ] **Bước 4:** chạy lại cùng `ExecuteAutoDebitIT`, `AutoDebitWithoutRedisLockIT`. Kỳ vọng: xanh.
- [ ] **Bước 5:** commit `feat(payment): show bank calls in the trace`.

### Task 6: Jaeger và test end-to-end

**Files:** sửa `infra/docker/docker-compose.yml`, `tests/e2e/…/E2eEnvironment.java`, `PremiumCollectionEndToEndIT.java`, `ClaimPayoutEndToEndIT.java`; tạo `tests/e2e/…/E2eJaeger.java`.

**Interfaces, Produces:** `E2eEnvironment.jaeger()` trả `E2eJaeger`: `List<JaegerSpan> trace(String traceId)`, `List<JaegerSpan> traceWithTag(String service, String key, String value)`, `int traceCount()`, `String everything()`; `record JaegerSpan(String service, String name, String spanId, String parentId, Map<String,String> tags, Duration took)`.

- [ ] **Bước 1: Compose.** Service `jaeger`, image `jaegertracing/jaeger:2.23.0`, profile `observability`, cổng `127.0.0.1:16686` và `127.0.0.1:4318`, `mem_limit: 256m`, lệnh `--set=extensions.jaeger_storage.backends.some_storage.memory.max_traces=5000`. Kiểm: `docker compose … config -q`; khởi động riêng `jaeger` trong project `insurbank-demo-web`, `GET /api/services` trả 200, log không báo lỗi cấu hình. Nếu `--set` bị từ chối thì gắn file cấu hình ở `infra/observability/jaeger/`.
- [ ] **Bước 2: Test đỏ.** Thêm container Jaeger vào `E2eEnvironment`; test đọc `/api/traces`:

| Test | Khẳng định |
| --- | --- |
| `PremiumCollectionEndToEndIT.shouldShowOneInstallmentAsOneTrace` | tìm theo `installment_id` → một mã vết, có span của cả hai service, đủ `PremiumDue`, `outbox PremiumDue`, `bank.debit`, `outbox PaymentSucceeded` và consumer kết quả ở Policy; mỗi span trừ gốc có cha nằm trong vết |
| `…shouldStaySilentWhileIdle` | chờ hết việc, đếm vết, đợi 30 giây → số vết không đổi |
| `…shouldKeepAccountAndCustomerOutOfTraces` | `everything()` không chứa `debit_account_ref`, `customer_ref` nào của dữ liệu test, không chứa `http.url` |
| `ClaimPayoutEndToEndIT.shouldTraceApprovalFromCallerToBankCredit` | test gửi `traceparent` tự sinh khi duyệt → vết đó có span HTTP của Policy, `outbox ClaimApproved`, consumer của Payment, `bank.credit` với `outcome=approved` |

- [ ] **Bước 3:** chạy `make e2e` khi chưa truyền endpoint cho service. Kỳ vọng: bốn test trên đỏ vì Jaeger trống, các test cũ xanh.
- [ ] **Bước 4:** truyền `--management.otlp.tracing.endpoint` trong `commonArgs`. Chạy lại. Kỳ vọng: xanh hết.
- [ ] **Bước 5:** commit `test(e2e): prove one premium and one payout are single traces`.

### Task 7: Tài liệu và kiểm cuối PR 1

**Files:** tạo `docs/adr/0025-trace-transactions-across-services.md`; sửa `docs/adr/README.md`, `docs/architecture.md` (dòng 176, mục 9), `docs/database-schema.md` (cột `headers`), `docs/runbook-alerts.md` (`OutboxStuck`: mở vết), `infra/README.md`, `README.md`, `CLAUDE.md` gốc và của hai service.

- [ ] **Bước 1:** ADR-0025: bối cảnh (H5, 12 phút 22 giây), ba hướng, chỗ được mở vết, danh sách thẻ, vì sao không lấy mẫu, giới hạn ở mục 14 của thiết kế. Nói rõ quan hệ với ADR-0018: không thay thế.
- [ ] **Bước 2:** sửa hai câu sai ở `architecture.md` mục 9. `CLAUDE.md` thêm ba luật: giao việc qua DB thì lưu `traceparent`; thẻ mới phải khai trong `ALLOWED_TAGS`; lỗi lần vết không lọt vào luồng tiền.
- [ ] **Bước 3:** chạy song song, ghi ra file: `mvn verify` Policy; `mvn verify` Payment; `make observability-test`; `make security-scan`. Sau đó `make e2e`, `make image-smoke` cho hai service (chạy bằng Java 21 như production; máy đang là Java 25).
- [ ] **Bước 4:** reviewer độc lập cho cả nhánh, kèm mục Trọng tâm review. Sửa theo quy trình TDD.
- [ ] **Bước 5:** commit `docs(tracing): record the decision and how to read a trace`. Hỏi Thien trước khi push và mở PR.

---

## PR 2: Job hồ sơ và AI Service

`A/` = `services/ai-intelligent-service/src/insurbank_ai/`, `AT/` = `services/ai-intelligent-service/tests/`.

### Task 8: Policy lưu mã vết cạnh hồ sơ

**Files:** tạo `services/policy-service/src/main/resources/db/migration/V10__claim_submission_traceparent.sql`; sửa `P/adapter/out/persistence/JdbcClaimSubmissionPersistenceAdapter.java`, `P/application/port/out/ClaimSubmissionPersistencePort.java`; test `PT/adapter/out/persistence/ClaimSubmissionTraceparentIT.java`, `InMemoryPolicyStore`.

**Interfaces, Produces:** `record Leased(ClaimSubmission submission, UUID leaseToken, String traceparent)`, `traceparent` có thể `null`. Adapter nhận thêm `Traces` và ghi `traces.current()` lúc INSERT.

- [ ] **Bước 1: Test đỏ:** `shouldReturnStoredTraceparentWithLease`; `shouldStoreNullOutsideAnySpan`; `shouldLeaseSubmissionWithBrokenTraceparent` (cột chứa `rac` → vẫn nhặt được); `shouldInsertFromPreviousRelease` (INSERT theo danh sách cột của V9 vẫn chạy, ADR-0021).
- [ ] **Bước 2:** chạy, kỳ vọng đỏ vì chưa có cột.
- [ ] **Bước 3:** `ALTER TABLE policy.claim_submission ADD COLUMN traceparent VARCHAR(55);` kèm comment vì sao không có `CHECK`. Câu `LEASE` trả thêm cột.
- [ ] **Bước 4:** chạy lại cùng `ClaimSubmissionIT`, `MigrateDatabaseIT`. Kỳ vọng: xanh.
- [ ] **Bước 5:** commit `feat(policy): store the trace next to a claim submission`.

### Task 9: Job hồ sơ nối tiếp vết

**Files:** tạo `P/application/port/out/WorkTracePort.java`, `P/infrastructure/tracing/StoredWorkTrace.java`; sửa `ProcessClaimSubmissionsService`, `SubmitClaimService`, `ReviewClaimService`, `P/config/ClaimSubmissionConfig.java`, `P/adapter/out/ai/AiServiceClient.java`, `P/adapter/in/web/ClaimSubmissionController.java`; test tương ứng.

**Interfaces, Produces:**

```java
public interface WorkTracePort {
    /** Chạy {@code work} đúng một lần. {@code resultToKeep} rỗng thì lượt chạy không để lại vết. */
    <T> T resume(String stored, String name, Supplier<T> work, Function<T, Optional<String>> resultToKeep);
}
```

- `Traces.PendingSpan` thêm `Scope makeCurrent()` (`close()` không ném lỗi) và `void fail(Throwable error, Map<String, String> tags)`: job cần chạy bên trong span để lời gọi AI, Payment và outbox thành con của nó.
- `StoredWorkTrace implements WorkTracePort`, constructor `(Traces traces)`.
- `ProcessClaimSubmissionsService` nhận thêm `WorkTracePort` ở cuối constructor; tên span `claim.process`; kết quả là tên của `Outcome`, rỗng với `WAITING_FOR_OCR`.
- `AiServiceClient(RestClient uploads, RestClient polling, RestClient slow, …)`: chỉ `polling` không gắn `ObservationRegistry`.

- [ ] **Bước 1: Test đỏ**

| Test | Khẳng định |
| --- | --- |
| `StoredWorkTraceTest.shouldRunWorkOnceWhenTracingIsBroken` | `BrokenTracer` → việc chạy đúng một lần, trả đúng kết quả |
| `…shouldRethrowWorkFailureUnchanged` | việc ném lỗi → cùng đối tượng lỗi, cả khi thư viện hỏng; span có `exception` |
| `…shouldLeaveNoTraceForUninterestingResult` | `resultToKeep` rỗng → không xuất span |
| `ProcessClaimSubmissionsServiceTest.shouldReportOutcomeUnlessWaitingForOcr` | `Pending` → rỗng; `RETRY_SCHEDULED`, `AWAITING_REVIEW` → có tên |
| `SubmitClaimServiceTest.shouldSendClaimIdWithTheImage` | trong lúc gọi `ocr.submit`, MDC `correlation_id` = mã hồ sơ được trả về |
| `ReviewClaimServiceTest.shouldDecideUnderClaimId` | sự kiện `ClaimApproved` ghi khi MDC = `claimId`; xong thì MDC trống |
| `ClaimSubmissionTracingIT.shouldTraceSubmissionToAssessment` | `POST /v1/claims` kèm `traceparent` → stub AI nhận cùng mã vết khi nộp ảnh và khi thẩm định, không nhận `traceparent` khi bị hỏi trạng thái; span mang `ocr.job_id` |
| `…shouldFindRejectedClaimByItsId` | từ chối hồ sơ → span HTTP có `correlation_id` = `claimId` |

- [ ] **Bước 2:** chạy, kỳ vọng đỏ.
- [ ] **Bước 3: Hiện thực.** `SubmitClaimService` sinh id và mã hồ sơ trước `ocr.submit`; thời điểm tạo hồ sơ giữ nguyên chỗ lấy. Controller gọi `traces.correlate(claimId)` sau `requireClaimId`. `AiServiceClient` gọi `traces.tag("ocr.job_id", …)` sau khi nộp ảnh.
- [ ] **Bước 4:** `mvn verify` Policy. Kỳ vọng: xanh, gồm `AiCircuitBreakerTest`, `ArchitectureTest`.
- [ ] **Bước 5:** commit `feat(policy): resume the trace in the claim job`.

### Task 10: AI Service nhận và ghi vết

**Files:** tạo `A/infrastructure/tracing.py`; sửa `A/main.py`, `A/core/logging.py`, `A/infrastructure/llm/{metered,factory}.py`, `pyproject.toml`, `uv.lock`; test `AT/unit/infrastructure/test_tracing.py`, `AT/unit/api/test_request_tracing.py`, `AT/unit/infrastructure/llm/test_metered.py`.

**Interfaces, Produces:**

```python
class Tracing:
    def __init__(self, tracer: Tracer, provider: TracerProvider | None = None) -> None: ...
    def current(self) -> str | None: ...                       # traceparent của span hiện tại
    def request(self, headers: Mapping[str, str], name: str) -> AbstractContextManager[SpanHandle]: ...
    def work(self, stored: str | None, name: str) -> AbstractContextManager[SpanHandle]: ...
    def finished(self, name: str, seconds: float, tags: Mapping[str, str | int]) -> None: ...
    def shutdown(self) -> None: ...

class SpanHandle(Protocol):
    def tag(self, key: str, value: str) -> None: ...
    def rename(self, name: str) -> None: ...
    def failed(self, error: type[BaseException]) -> None: ...

def build_tracing(env: Mapping[str, str]) -> Tracing: ...      # không có OTEL_EXPORTER_OTLP_TRACES_ENDPOINT → không gửi
```

- [ ] **Bước 1: Test đỏ**

| Test | Khẳng định |
| --- | --- |
| `test_off_without_endpoint` | không tạo provider, không mở kết nối; log vẫn có `trace_id` của bên gọi |
| `test_never_starts_its_own_trace` | request không có `traceparent`, hoặc cờ `-00` → không xuất span |
| `test_accepts_random_flag` / `test_ignores_malformed_traceparent` | `-03` → cùng mã vết; `rac`, rỗng → không lỗi, không span |
| `test_request_span_uses_route_template` | `POST /v1/claims/assess` → tên `POST /v1/claims/assess`, thẻ `method`, `uri`, `status`, `correlation_id`; không có query, không có tên file |
| `test_health_and_metrics_are_silent` | không span |
| `test_log_lines_carry_trace_id` | dòng JSON có `trace_id`, `span_id`, `correlation_id` |
| `test_model_call_becomes_child_span` | `llm.vision`, `llm.chat` là con của span đang mở, có `model`, `outcome`, số token |
| `test_broken_tracing_keeps_model_result` | `finished` ném lỗi → kết quả của model giữ nguyên |
| `test_exception_message_never_exported` | lỗi có thông điệp → span chỉ có `exception` là tên loại |

- [ ] **Bước 2:** `uv run pytest -q` các file trên, kỳ vọng đỏ.
- [ ] **Bước 3: Hiện thực.** `uv add opentelemetry-sdk opentelemetry-exporter-otlp-proto-http` (giữ nguyên bản `opentelemetry-api` trong lock). Provider với `ParentBased(root=ALWAYS_OFF)`, `BatchSpanProcessor`, timeout 2 giây, `service.name=ai-intelligent-service`; không đặt provider toàn cục, để mỗi ứng dụng test có bản riêng. Span mở với `record_exception=False`, `set_status_on_exception=False`. Lifespan gọi `shutdown()` sau khi worker dừng.
- [ ] **Bước 4:** `uv run pytest && uv run ruff check . && uv run --group datagen mypy src evals`. Kỳ vọng: xanh.
- [ ] **Bước 5:** commit `feat(ai): join the caller's trace and show model calls`.

### Task 11: Worker đọc ảnh nối tiếp vết

**Files:** tạo `services/ai-intelligent-service/alembic/versions/0005_ocr_job_trace.py`, `A/application/ports/work_trace.py`; sửa `ocr_job_repository.py`, `application/ports/ocr_jobs.py`, `application/ocr/process_job.py`, `api/v1/ocr.py`, `main.py`; test `test_process_job.py`, `test_ocr_job_repository.py`, `test_migrations.py`.

**Interfaces:**
- Consumes: `Tracing.current()`, `Tracing.work()`.
- Produces: `ClaimedJob` thêm ở cuối `traceparent: str | None = None`, `correlation_id: str | None = None`; port `WorkTrace.resume(job: ClaimedJob) -> AbstractContextManager[Callable[[str], None]]` (gọi hàm nhận được để báo kết quả); `ProcessOcrJob(…, trace: WorkTrace)`; `_process` trả `SUCCEEDED`, `FAILED`, `RETRY_SCHEDULED` hoặc `LEASE_LOST`.

- [ ] **Bước 1: Test đỏ:** `test_job_keeps_trace_and_correlation_of_first_submission` (nộp lại cùng ảnh → vẫn mã của lần đầu); `test_claim_returns_null_trace_for_old_rows`; `test_worker_span_continues_stored_trace` (tên `ocr.process`, thẻ `ocr.job_id`, `attempts`, `outcome`); `test_each_attempt_is_one_span` (lỗi rồi thử lại → hai span cùng vết); `test_worker_logs_under_claim_id` (và lượt sau không còn mã của lượt trước); `test_broken_trace_does_not_stop_job`; `test_upgrade_downgrade_0005`.
- [ ] **Bước 2:** chạy, kỳ vọng đỏ.
- [ ] **Bước 3: Hiện thực.** Repository tự ghi mã vết và `correlation_id` từ contextvars lúc INSERT; `NewJob` không đổi. Endpoint nộp ảnh gắn thẻ `ocr.job_id`.
- [ ] **Bước 4:** `uv run pytest`, `uv run pytest -m integration`, ruff, mypy. Kỳ vọng: xanh.
- [ ] **Bước 5:** commit `feat(ai): resume the submission's trace in the OCR worker`.

### Task 12: E2E và tài liệu PR 2

- [ ] **Bước 1:** `E2eAiStub` ghi lại `traceparent` của từng request. Test đỏ `ClaimSubmissionEndToEndIT.shouldCarryOneTraceFromSubmissionToPayout`: hồ sơ sạch nộp kèm `traceparent` → một vết từ `POST /v1/claims`, `claim.process`, `outbox ClaimApproved` tới `bank.credit`; AI giả nhận cùng mã khi thẩm định. Nộp sáu request cùng khóa → `ocr.job_id` trong vết trùng `ocr_job_id` của hồ sơ.
- [ ] **Bước 2:** cập nhật `docs/database-schema.md`, `docs/architecture.md`, `docs/runbook-alerts.md` (`ClaimSubmissionWaiting`, `ClaimSubmissionFailed`: tìm vết theo mã hồ sơ), README của hai service, `CLAUDE.md` (migration kế tiếp của Policy là `V11`).
- [ ] **Bước 3:** `mvn verify` Policy, `make e2e`, `make security-scan`, `make image-smoke` cho Policy và AI, `make k8s-test`. Reviewer độc lập. Hỏi trước khi push.

---

## PR 3: Gateway và lượt chạy thật

### Task 13: Gateway mở vết

**Files:** tạo `services/api-gateway/src/main/java/com/insurbank/gateway/tracing/{package-info,TraceBoundary,AllowlistedSpanExporter,TracingConfig}.java`; sửa `pom.xml`, `application.yml`; test `GatewayBffIT.java`, `tracing/TraceBoundaryTest.java`, `tracing/AllowlistedSpanExporterTest.java`.

**Interfaces, Produces:** `final class TraceBoundary implements HttpHandlerDecoratorFactory`, chạy trước bộ đo của server.

- [ ] **Bước 1: Test đỏ.** `GatewayBffIT` đổi `@AutoConfigureObservability(tracing = false)` thành bật lần vết.

| Test | Khẳng định |
| --- | --- |
| `TraceBoundaryTest.shouldDropEveryExternalTraceHeader` | `traceparent`, `tracestate`, `baggage`, `b3`, mọi `X-B3-*`, viết hoa hay thường → không header nào còn giá trị của bên ngoài |
| `GatewayBffIT.shouldReplaceCallerTraceOnWrite` | `POST` kèm `traceparent` tự chế → Policy nhận mã khác, cờ có lấy mẫu; đúng một vết ở Gateway |
| `…shouldMarkReadsAsNotSampled` | `GET`, `HEAD` → Policy nhận cờ `-00`; không span nào được xuất |
| `…shouldNotTraceManagementPort` | gọi `/actuator/prometheus` ở cổng quản trị → không span |
| `…shouldNotExportFullUri` | `POST` có query → không thẻ nào chứa query hay mã hồ sơ trong URL |
| `…shouldPrintTraceIdInGatewayLog` | dòng log trong lúc xử lý request có `trace=` |

- [ ] **Bước 2:** chạy, kỳ vọng đỏ.
- [ ] **Bước 3: Hiện thực.** `pom.xml`: bridge OTel, exporter và bộ gửi như Task 1, cùng `opentelemetry.version` 1.69.1. `spring.reactor.context-propagation: auto`. Bộ lấy mẫu mặc định với xác suất 1.0: request đọc đã mang cờ `-00`.
- [ ] **Bước 4:** `mvn verify` Gateway, `make web-test`, `make web-check`. Kỳ vọng: xanh; CSP không đổi.
- [ ] **Bước 5:** commit `feat(gateway): start the trace and refuse outside trace ids`.

### Task 14: Chạy thật, ảnh, tài liệu

- [ ] **Bước 1:** nhờ Thien đóng bớt ứng dụng (Ollama cần bộ nhớ). Chạy bốn service với Jaeger trong project `insurbank-demo-web`, `GEMINI_API_KEY` rỗng, chỉ dữ liệu giả lập.
- [ ] **Bước 2:** nộp và duyệt một hồ sơ H5. Lập bảng so từng đoạn trong Jaeger với giờ trong log: đọc ảnh, thẩm định, chờ hỏi, duyệt tới tiền. Lệch quá 1 giây thì tìm nguyên nhân trước khi viết tài liệu.
- [ ] **Bước 3:** tắt Jaeger giữa chừng, thu một kỳ phí và duyệt một hồ sơ: tiền vẫn đi đúng, service tắt đúng hạn.
- [ ] **Bước 4:** chụp hai ảnh (vết nộp hồ sơ, vết duyệt tới tiền), kiểm không có dữ liệu cá nhân. README gốc và `docs/demo/README.md`: một câu dẫn, hai ảnh, cách tìm theo mã hồ sơ.
- [ ] **Bước 5:** `make security-scan`, `make image-smoke` cho Gateway, `make e2e`. Reviewer độc lập. Commit `docs(tracing): show a claim from click to payout`. Hỏi trước khi push. Dừng đúng những tiến trình đã khởi động.

---

## Phủ bảng kiểm chứng của thiết kế (mục 12)

| Điều phải đúng | Task |
| --- | --- |
| Lần vết hỏng không hỏng tiền | 2, 3, 5, 9, 10, 11 |
| Nơi nhận chết không ảnh hưởng | 1, 5, 14 |
| Mã vết hỏng trong DB | 2, 3, 8, 10 |
| Kỳ phí là một vết | 6 |
| Duyệt tới tiền là một vết | 6 |
| Vết nối qua job hồ sơ và qua AI | 9, 11, 12 |
| Không lộ dữ liệu | 1, 6, 10, 13 |
| Không có rác | 1, 6, 10 |
| Gateway không tin mã bên ngoài | 13 |
| Cả luồng thật | 14 |
