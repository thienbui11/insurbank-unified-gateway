# Payment Service: ghi chú cho Claude

Đọc kèm `CLAUDE.md` gốc. Thiết kế chi tiết: ADR-0005, 0006, 0007, `docs/database-schema.md`.

## Đã hiện thực (Tuần 1)

| Thành phần | File |
| --- | --- |
| Aggregate + máy trạng thái | `domain/model/Payment.java`, `PaymentStatus.java`, `Money.java`, `InstallmentCharge.java` |
| Use case auto-debit | `application/service/ExecuteAutoDebitService.java` (TX1 → ngân hàng → TX2 bằng `TransactionOperations`) |
| Persistence | `adapter/out/persistence/*` (JPA + `@Version`, lịch sử trạng thái bằng JDBC) |
| Outbox | `infrastructure/outbox/JdbcOutboxAdapter.java` (payload JSONB theo tên field Avro) |
| Ngân hàng giả lập | `adapter/out/bank/MockCoreBankAdapter.java` (`FOR UPDATE`, idempotent theo `external_ref`; bean do `PaymentConfig.coreBank` tạo, `@Profile({"local","test"})`) |
| Wiring | `config/PaymentConfig.java` (use case tạo bằng `@Bean`, không annotation Spring trong service) |
| IT | `ExecuteAutoDebitIT` (50 luồng, hết tiền, tài khoản khóa), `AutoDebitBankTimeoutIT` (UNKNOWN) |

## Đã hiện thực (Tuần 3)

| Thành phần | File |
| --- | --- |
| Redis lock | `application/port/out/DistributedLockPort.java`, `infrastructure/lock/RedissonDistributedLockAdapter.java` |
| Inbox | `application/port/out/InboxPort.java`, `infrastructure/inbox/JdbcInboxAdapter.java` (ghi trong TX1) |
| Consumer | `adapter/in/messaging/PremiumDueConsumer.java`, `infrastructure/messaging/KafkaConsumerConfig.java` (retry/DLT) |
| Outbox relay | `infrastructure/outbox/OutboxRelay.java`, `OutboxAvroConverter.java` (JSONB → Avro theo schema) |
| IT | `RedissonDistributedLockAdapterIT`, `AutoDebitWithoutRedisLockIT`, `PremiumDueConsumerIT`, `OutboxRelayIT` (Kafka thật, Schema Registry `mock://`, nền `AbstractKafkaIT`) |

- Profile mặc định **không có** `CoreBankPort`: chưa có adapter ngân hàng thật thì ứng dụng không khởi động (cố ý, tránh chạy production với ngân hàng giả). Chạy local dùng profile `local`.
- Luồng Kafka không dùng bảng `idempotency_key`: lặp lệnh được chặn bởi inbox (`processed_event`, theo `eventId`), tra `payment.idempotency_key` và partial unique index. Bảng `idempotency_key` dành cho `POST /payments` (Idempotency-Key header).
- Thứ tự trong `ExecuteAutoDebitService`: đọc theo khóa idempotency (không lock) → Redis lock → TX1 (inbox + INSERT payment + PROCESSING) → ngân hàng → TX2 → unlock. Lock bận → `LockNotAcquiredException`, chưa ghi gì, Kafka giao lại.
- **Inbox nằm trong TX1**, không phải transaction riêng (ADR-0011): commit inbox trước rồi pod chết thì sự kiện mất.
- Dọn `idempotency_key` quá `expires_at` cũng nằm trong `HousekeepingJob`.

### `POST /v1/payments` (MANUAL_API, ADR-0013)

| Thành phần | File |
| --- | --- |
| Use case | `application/service/CreateManualPaymentService.java`, `GetPaymentService.java`; `BankDebitStep.java` (gọi ngân hàng + chốt kết quả, dùng chung với auto-debit) |
| Idempotency | `application/port/out/IdempotencyPort.java`, `infrastructure/idempotency/JdbcIdempotencyAdapter.java` |
| Web | `adapter/in/web/PaymentController.java` (POST, GET `/v1/payments/{id}`), `infrastructure/error/ProblemDetailsHandler.java`, `infrastructure/security/SecurityConfig.java` |
| Test | `CreateManualPaymentServiceTest`, `PaymentApiIT` (MockMvc + `jwt()` có scope `payments:collect`, 20 request song song cùng khóa / khác khóa, token chỉ có `claims:*` bị 403) |

- Cả `/v1/payments` và `/v1/payments/**` (mọi method) cần `SCOPE_payments:collect` (`SecurityConfig`). Keycloak chỉ cấp scope này qua vai trò `payments-collector`, tách khỏi vai trò bồi thường. 403 xảy ra ở filter, trước use case: không ghi khóa idempotency, không trừ tiền.
- Chỉ thu lại kỳ có payment mới nhất `FAILED`; `InstallmentCharge` (kể cả tài khoản) lấy từ payment đó, KHÔNG từ client. `amount` của client chỉ để đối chiếu (422 `AMOUNT_MISMATCH`). Q1: kỳ đang PENDING/PROCESSING/UNKNOWN → 409 `PAYMENT_IN_PROGRESS`.
- Idempotency ở use case (không filter): claim (TX riêng) → tìm payment theo `payment.idempotency_key` = `manual:` + SHA-256(clientId, key, hash) → chọn nguồn → lock → TX1 → ngân hàng → TX2 (kết quả + outbox + `COMPLETED`). Lỗi nghiệp vụ 4xx được lưu; lock bận và 5xx thì xóa khóa.
- `client_id` = JWT `azp`, không có thì `sub`. `request_hash` tính từ DTO đã parse (`"250000"` = `"250000.00"`). Response trả lại có header `Idempotent-Replayed: true`.
- `response_body` ghi bằng mapping viết tay trong `JdbcIdempotencyAdapter`: đổi field của `PaymentView` thì phải giữ tương thích JSON đã lưu (24 giờ).
- Lỗi: `Problems.of(status, CODE, title, detail)` → `type` = `https://insurbank.dev/problems/<code-kebab>`, thuộc tính `code`. Không đưa giá trị client gửi vào `detail`.
- Dọn dữ liệu: `infrastructure/housekeeping/HousekeepingJob.java` xóa outbox `SENT` > 7 ngày và `processed_event` > 30 ngày, theo lô `FOR UPDATE SKIP LOCKED`, index ở `V6`. Không tự xóa outbox `NEW`/`FAILED`. Hạn lưu < 1 ngày bị chặn lúc khởi động. Test: `HousekeepingIT`, `HousekeepingJobTest`.

### Đối soát (ADR-0012)

| Thành phần | File |
| --- | --- |
| Use case | `application/port/in/ReconcilePaymentsUseCase.java`, `application/service/ReconcilePaymentsService.java`, `ReconciliationSettings.java` |
| Lịch chạy | `adapter/in/scheduling/PaymentReconciliationJob.java` (60 s, mọi pod, counter `payment.reconciliation.payments{outcome}`) |
| Giám sát | `infrastructure/observability/StuckPaymentMetrics.java` (gauge `payment.awaiting.reconciliation.oldest.age`) |
| Ngân hàng | `CoreBankPort.inquire(externalRef)`; `DebitInstruction.expiresAt` = `Payment.debitInstructionExpiresAt()` (`createdAt` + 2 phút) |
| Test | `ReconcilePaymentsServiceTest`, `PaymentReconciliationIT` (mất phản hồi + 8 pod cùng đối soát, pod chết trước khi gửi + lệnh đến trễ) |

- Job **chỉ tra cứu**, không bao giờ gọi `debit`. Đọc lại payment khi đang giữ lock `lock:policy:{policyId}`, gọi ngân hàng ngoài transaction, cập nhật theo `version` vừa đọc (optimistic lock: nhiều pod chỉ một pod chốt được).
- "Ngân hàng không có lệnh" chỉ thành `FAILED` (`BANK_NOT_RECEIVED`, retryable) khi đã quá `expiresAt + not-found-grace` (5 phút); trước đó giữ nguyên. Ngân hàng giả lập từ chối lệnh quá hạn (`INSTRUCTION_EXPIRED`).
- Cấu hình `insurbank.reconciliation.*` (`min-age` 2m, `not-found-grace` 5m, `batch-size`, `max-per-run`). Profile `test` tắt job; IT gọi `reconcileStuckPayments()` trực tiếp.

### Chi bồi thường (Tuần 9, PR 9b)

Thiết kế: [`docs/plans/2026-12-18-claim-payout-week9-design.md`](../../docs/plans/2026-12-18-claim-payout-week9-design.md), mục 5.

| Thành phần | File |
| --- | --- |
| Aggregate + máy trạng thái | `domain/model/Disbursement.java`, `DisbursementStatus.java`, `ClaimPayout.java` |
| Use case | `application/service/ExecuteDisbursementService.java`, command `ExecuteDisbursementCommand.ofApprovedClaim(...)` |
| Consumer | `adapter/in/messaging/ClaimApprovedConsumer.java` (topic `insurbank.claim.approved.v1`, DLT `.DLT`) |
| Persistence | `adapter/out/persistence/JdbcDisbursementPersistenceAdapter.java` (JDBC, `ON CONFLICT DO NOTHING`, `WHERE version = ?`) |
| Ngân hàng | `CoreBankPort.credit` / `inquireCredit`, `CreditInstruction.expiresAt` = `Disbursement.creditInstructionExpiresAt()` (`createdAt` + 2 phút) |
| Test | `DisbursementTest`, `ExecuteDisbursementServiceTest`, `ClaimApprovedConsumerTest`, `ExecuteDisbursementIT` (10 luồng cùng sự kiện, 10 sự kiện cùng claim, tài khoản khóa, CHECK), `DisbursementBankTimeoutIT`, `ClaimApprovedConsumerIT` |

- Luồng: đọc theo `claim:{claimId}` → TX1 (inbox + INSERT `disbursement` `PENDING → PROCESSING`) → `credit` ngoài transaction → TX2 (`SUCCEEDED` / `FAILED` / `UNKNOWN`).
- **Không Redis lock**: chống chi trùng bằng inbox, hai unique index (`uq_disbursement_idempotency`, `uq_disbursement_active_per_claim`) và ngân hàng idempotent theo `external_ref`.
- `insertIfAbsent` dùng `ON CONFLICT DO NOTHING` **không nêu cột**, chứ không bắt lỗi trùng khóa: lỗi ràng buộc hủy cả TX1 (mất dòng inbox). Nêu một index thì hai luồng chèn cùng lúc gặp lỗi trùng khóa hoặc deadlock ở index kia.
- Lệnh chi đã có ở bất kỳ trạng thái nào (kể cả `PROCESSING`, `UNKNOWN`, `FAILED`) thì sự kiện giao lại không gọi ngân hàng nữa. `FAILED` không tự tạo lệnh mới: phải có người duyệt bấm chi lại (mục dưới).
- Payment chi đúng `approvedAmount` Policy đã chốt. Command từ chối quyết định khác `APPROVE`/`PARTIAL` và Fraud Score ngoài `[0, 60)` → consumer ném `InvalidMessageException` → DLT.
- Không phát sự kiện kết quả (chưa có `ClaimPaid`).

### Chi lại khoản thất bại (ADR-0023)

| Thành phần | File |
| --- | --- |
| Domain | `Disbursement.retry(id, requestedBy, now)` (chỉ nhận `FAILED`), `retryKeyOf`, `DisbursementNotRetryableException` |
| Use case | `RetryDisbursementUseCase` → `application/service/RetryDisbursementService.java`; `BankCreditStep` (gọi ngân hàng + TX2) dùng chung với lần chi đầu |
| API | `POST /v1/disbursements/{id}/retry`, scope `claims:approve`, luật riêng trong `SecurityConfig` (thiếu nó thì mọi token hợp lệ chi lại được) |
| Migration | `V11__disbursement_retry.sql`: `retry_of`, `requested_by`, `uq_disbursement_active_per_claim`, hai index đọc |
| Giám sát | Gauge `payment.disbursement.failed.unresolved`, cảnh báo `ClaimPayoutFailed` |
| Test | `RetryDisbursementServiceTest`, `RetryDisbursementIT` (50 luồng), `DisbursementConstraintsIT`, `RetryDisbursementApiIT`, `FailedPayoutMetricsIT`, `ManualPayoutRunbookIT`, e2e `ClaimPayoutEndToEndIT` (hai pod) |

- Mỗi lần chi lại là một dòng mới, khóa `retry:{id lệnh thất bại}`, `id` mới (= `external_ref`). Không bao giờ mở lại hay sửa dòng `FAILED`.
- `UNKNOWN`, `PROCESSING` không chi lại được (409): tiền có thể đã đi, chờ đối soát.
- Bấm lại nhận đúng lệnh đã có (`Idempotent-Replayed: true`). 201 khi lệnh đã có kết quả cuối, 202 khi chưa.
- Không trả `requested_by` ra API, không ghi nó vào log hay nhãn số liệu.
- **Câu SQL chi tay nằm trong `docs/runbook-alerts.md`**, `ManualPayoutRunbookIT` đọc và chạy chính câu đó. Đổi bảng `disbursement` thì sửa cả runbook.

### Đối soát lệnh chi (Tuần 9, PR 9c)

| Thành phần | File |
| --- | --- |
| Use case | `application/port/in/ReconcileDisbursementsUseCase.java`, `application/service/ReconcileDisbursementsService.java` (dùng chung `ReconciliationSettings`, `ReconciliationSummary`) |
| Persistence | `DisbursementPersistencePort.findById`, `findAwaitingReconciliation` (keyset `(updated_at, id)` trên `ix_disbursement_reconcile`, V8) |
| Lịch chạy | `PaymentReconciliationJob` chạy hai lượt độc lập (payment rồi lệnh chi), counter `payment.reconciliation.disbursements{outcome}` |
| Giám sát | `StuckPaymentMetrics`: gauge `payment.disbursement.awaiting.reconciliation.oldest.age` |
| Test | `ReconcileDisbursementsServiceTest`, `PaymentReconciliationJobTest`, `DisbursementReconciliationIT` (mất phản hồi + 8 pod, pod chết trước khi gửi + lệnh đến trễ, PROCESSING còn mới), e2e `ClaimPayoutEndToEndIT` |

- Job **chỉ gọi `inquireCredit`**, không bao giờ `credit`. Credited → `SUCCEEDED`; Declined → `FAILED` (mã của ngân hàng); InProgress → giữ nguyên; NotFound → giữ nguyên cho tới `creditInstructionExpiresAt + not-found-grace`, sau đó `FAILED` `BANK_NOT_RECEIVED`.
- **Không Redis lock** (khác đối soát payment): luồng chi không dùng lock nên không có gì để phối hợp; optimistic lock theo `version` đủ để nhiều pod chỉ một pod chốt. Thua → `SKIPPED`.
- Không ghi outbox (chưa có `ClaimPaid`); `FAILED` không tự chi lại.
- `ReconciliationSettings` là một bean dùng chung (`PaymentConfig.reconciliationSettings`), cùng cấu hình `insurbank.reconciliation.*`.

### Dữ liệu cho hồ sơ bồi thường (Tuần 10, PR 10a)

Thiết kế: [`docs/plans/2026-12-21-claim-submission-week10-design.md`](../../docs/plans/2026-12-21-claim-submission-week10-design.md), mục 6.

| Thành phần | File |
| --- | --- |
| Đặc trưng hành vi | `domain/model/BehaviorFeatures` (công thức), `AccountActivity`; `GetBehaviorFeaturesQuery` → `GetBehaviorFeaturesService` (không transaction) |
| Port ra | `AccountActivityPort` (lịch sử tài khoản đã lọc), hiện thực `MockAccountActivityAdapter` (`@Profile local/test`, đọc `mock_core_bank`) |
| API | `AccountController`: `GET /v1/accounts/{accountRef}/behavior-features?asOf=` (scope `accounts:behavior:read`); `DisbursementController`: `GET /v1/disbursements?claimId=` (scope `claims:submit` hoặc `claims:approve`), mọi lần chi của hồ sơ, mới nhất trước |
| Migration | `db/migration-local/V10__mock_core_bank_account_opened.sql`: `account.opened_on` |
| Test | `BehaviorFeaturesTest`, `GetBehaviorFeaturesServiceTest`, `ClaimSupportApiIT` (sổ cái H5 → 39 / 0 / true, biên cửa sổ theo giờ Việt Nam) |
| Seed demo | `DemoSeedIT` nạp chính `mock-data/seed/payment_seed.sql`: đặc trưng hành vi của 6 ca demo tại ngày sự cố (chỉ H5 bất thường), mọi tài khoản demo `ACTIVE`, số dư khớp sổ cái, chạy lại không nhân đôi. Sửa seed thì chạy test này (CI Payment chạy cả khi file seed đổi) |

- Chỉ trả **đặc trưng đã tổng hợp** (`accountAgeDays`, `salaryCredits3m`, `thirdPartyCreditBeforePremium`), không bao giờ trả giao dịch thô: Policy và AI không cần, và không nên thấy, sổ cái của khách.
- Cửa sổ 3 tháng `[asOf - 3 tháng, asOf]` theo ngày giờ Việt Nam (`insurbank.mock-bank.business-zone`). "Tiền bên thứ ba vào trước khi đóng phí" = khoản `TRANSFER_IN` trong 7 ngày trước (hoặc cùng ngày) một lần trích phí.
- `opened_on` NULL → `accountAgeDays = null` (AI coi là không có tín hiệu), không đoán.
- `GET /v1/disbursements` không trả tài khoản nhận tiền.
- Luật cho API đọc ở `SecurityConfig` **không ghi `HttpMethod.GET`** và đứng sau luật `POST` cùng đường dẫn: Spring trả lời `HEAD` bằng hàm xử lý `GET`, luật chỉ ghi `GET` thì `HEAD` lọt xuống `anyRequest()`; test 403 gọi cả hai phương thức (`ClaimSupportApiIT`).

## Máy trạng thái `payment.status`

| Từ | Sang | Khi nào |
| --- | --- | --- |
| (mới) | `PENDING` | TX1: INSERT. Chắc chắn **chưa** gọi ngân hàng, retry an toàn |
| `PENDING` | `PROCESSING` | Vẫn TX1, ngay trước khi gọi ngân hàng |
| `PROCESSING` | `SUCCEEDED` | TX2: ngân hàng trả thành công. Bắt buộc có `bank_reference`, `completed_at` |
| `PROCESSING` | `FAILED` | TX2: ngân hàng từ chối (`INSUFFICIENT_FUNDS`, `ACCOUNT_BLOCKED`). Có `failure_code`, `completed_at` |
| `PROCESSING` | `UNKNOWN` | TX2: timeout / lỗi mạng. **Không tự retry**, chờ đối soát |
| `UNKNOWN`, `PROCESSING` treo | `SUCCEEDED` / `FAILED` | Job đối soát hỏi ngân hàng bằng `payment.id` (= `external_ref`), ADR-0012 |

Mọi chuyển trạng thái khác ném `InvalidPaymentTransitionException`. Mỗi lần chuyển ghi `payment_status_history`. Chuyển trạng thái nằm trong domain (`Payment.markSucceeded(...)`), không set field từ service.

## Chống trừ trùng

- Partial unique index `uq_payment_active_per_installment`: INSERT trùng (`DataIntegrityViolationException` với tên constraint đó) nghĩa là đã có payment còn hiệu lực → **trả về payment hiện có**, không phải lỗi 500.
- Idempotency HTTP: PK `(client_id, idem_key)`, `request_hash` = SHA-256(method + path + body chuẩn hóa), lease `locked_until` 30 s. Bảng kết quả 422 / 409 + `Retry-After` / replay response: xem ADR-0006. Lỗi 5xx thì xóa bản ghi để client retry.
- Luồng Kafka dùng khóa `autodebit:{premiumScheduleId}:{collectAttempt}`; chi bồi thường dùng `claim:{claimId}`.
- Redis lock `lock:policy:{policyId}`, `tryLock(2s)` không leaseTime (watchdog). Không lấy được lock thì không xử lý, để Kafka giao lại; **không** coi lock là đảm bảo đúng đắn.
- **Redis sập: fail-closed** (ADR-0011): lỗi Redisson nổi lên, chưa ghi gì, Kafka giao lại; job đối soát giữ nguyên payment. Không có chế độ chạy không lock. Test: `redisDownFailsClosed...` trong `ExecuteAutoDebitServiceTest`, `ReconcilePaymentsServiceTest`.

## Ngân hàng giả lập (`mock_core_bank`, chỉ profile local/test)

- Bean `coreBank` (`PaymentConfig`) = `MockCoreBankAdapter` bọc trong `MeteredCoreBank`, là bean `CoreBankPort` duy nhất. `MeteredCoreBank` ghi timer `payment.bank.calls{operation, outcome}`, ghi thanh `bank.<operation>` vào vết đang chạy (ADR-0025), và **nuốt lỗi của chính việc ghi**: để lỗi đó lọt ra thì `BankDebitStep` ghi `UNKNOWN` cho một lần thu đã thành công. Adapter thật cũng phải được bọc như vậy.
- `MockCoreBankAdapter` hiện thực `CoreBankPort`, idempotent theo `external_ref` (bảng `debit_request` cho trích nợ, `credit_request` cho ghi có, V9). Ghi có: tài khoản `FROZEN`/`CLOSED` → `ACCOUNT_BLOCKED`, sổ cái chiều `C`, nhóm `CLAIM_PAYOUT`. `inquire` đọc `debit_request`; lệnh quá `expiresAt` bị từ chối và không ghi bản ghi.
- `insurbank.mock-bank.lost-response-account-refs` (mặc định rỗng): với các tài khoản này ngân hàng giả lập commit lệnh trừ rồi ném `SimulatedLostResponseException`, để test end-to-end đi qua luồng `UNKNOWN` → đối soát. Chỉ tồn tại cùng ngân hàng giả lập (profile `local`/`test`).
- Trừ số dư: `SELECT ... FOR UPDATE` trên `account` (dòng nóng), hoặc UPDATE có điều kiện `WHERE balance >= :amt`. `CHECK (balance >= 0)` là lưới an toàn cuối.
- Mỗi lần trừ ghi `ledger_entry` (direction `D`, category `PREMIUM`). Bảng partition theo tháng: PK `(id, booked_at)`.
- Production thay bằng adapter gọi API core banking; application service không được biết đang dùng bản giả.

## Migration

- `db/migration`: V1-V4, V6-V8, V11 (bất biến khi đã lên `main`). `db/migration-local`: V5 ngân hàng giả lập, V9 lệnh ghi có của ngân hàng giả lập, V10 ngày mở tài khoản (`opened_on`, cho đặc trưng hành vi).
- V6 (index cho job dọn) và V7 (`ix_payment_schedule`) dùng `CREATE INDEX CONCURRENTLY`: Flyway tự chạy ngoài transaction, nên file đó chỉ chứa câu CONCURRENTLY. **Bắt buộc** `spring.flyway.postgresql.transactional-lock: false`; để mặc định thì Flyway giữ một transaction mở làm khóa và CONCURRENTLY chờ nó mãi (migrate treo, không báo lỗi). Migration production tiếp theo là **V12** (V9, V10 đã dùng ở `db/migration-local`, Flyway gộp hai location nên version không được trùng).
- `config/MigrateDatabase` chỉ chạy Flyway rồi thoát: Job trên Kubernetes chạy nó trước khi thay pod (ADR-0021). Trong cụm, pod tắt Flyway (`SPRING_FLYWAY_ENABLED=false`); chạy ở máy hay Compose thì service vẫn tự migrate khi khởi động.
- Test Testcontainers cần profile `test` có `spring.flyway.locations: classpath:db/migration,classpath:db/migration-local` (tạo `application-test.yml` khi viết IT đầu tiên).

## Kafka

- Consume: `insurbank.policy.premium-due.v1` (thu phí), `insurbank.claim.approved.v1` (chi bồi thường). Cùng group `payment-service`, cùng bảng inbox.
- Produce qua outbox: `insurbank.payment.succeeded.v1`, `insurbank.payment.failed.v1`, key `policyId`, header `event_id` (= `outbox_event.id`) + header lưu trong cột `headers` (`correlation_id`). `headers.traceparent` không chép thẳng ra Kafka: relay mở span `outbox <eventType>` từ `created_at` rồi gửi mã của span đó (ADR-0025).
- `auto.register.schemas: false` ở mặc định; chỉ profile local bật true. Ghi bằng schema của chính bản code đang chạy, không phải bản mới nhất trên Registry (ADR-0020, `ProducerSchemaIT` với Registry thật). Subject `insurbank.policy.premium-due.v1.DLT-value` và `insurbank.claim.approved.v1.DLT-value` cũng phải được đăng ký (cùng schema với topic gốc).
- Lỗi consumer (`KafkaConsumerConfig`): lỗi tạm thời retry vô hạn, backoff 1 s → 60 s; `InvalidMessageException` / deserialize lỗi → `<topic>.DLT`. Ack từng record, `max-poll-records: 20`. Commit offset đầu tiên ngay khi được giao partition để lag luôn đo được (ADR-0018).
- Relay: lỗi Kafka giữ `NEW` (`attempts` + `last_error`); payload không chuyển được sang Avro → `FAILED`. Metric `outbox.oldest.new.age` (giây), `outbox.relay.events{result}`.
- Profile `test` tắt listener và relay (`insurbank.kafka.listeners.auto-startup`, `insurbank.outbox.relay.enabled`); `AbstractKafkaIT` bật lại. Relay trong IT không tự chạy, test gọi `relayPending()`; riêng `SlowJobIsolationIT` cho job tự chạy để kiểm ngân hàng chậm không chặn relay.
- Lần vết: `@SpringBootTest` mặc định tắt, IT cần vết thì kế thừa `AbstractTracingIT` (topic `traced.*` và consumer group riêng). `AutoDebitWithDeadTraceReceiverIT` giữ bất biến: nơi nhận vết chết thì vẫn trừ tiền đúng một lần. `ConsumerTracingIT` giữ bất biến: thư viện lần vết hỏng trong consumer thì không mất sự kiện (`FailingSpans` làm nó hỏng với riêng một vết).
