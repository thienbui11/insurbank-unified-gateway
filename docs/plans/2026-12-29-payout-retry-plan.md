# Kế hoạch triển khai: chi lại khi lệnh chi bồi thường thất bại (PR 1)

> **Cho agent thực thi:** BẮT BUỘC dùng sub-skill `superpowers:subagent-driven-development` hoặc `superpowers:executing-plans` để làm từng task. Các bước dùng checkbox (`- [ ]`).

**Mục tiêu:** người duyệt chi lại được một lệnh chi đã `FAILED` qua API, không cách nào chi hai lần cho một hồ sơ, và có cảnh báo khi còn khoản chi thất bại chưa ai xử lý.

**Kiến trúc:** mỗi lần chi lại là một dòng `disbursement` mới, trỏ về lệnh thất bại bằng `retry_of`. Database giữ luật "mỗi hồ sơ một lệnh chưa thất bại" bằng partial unique index. Luồng xử lý dùng lại khuôn TX1 → ngân hàng → TX2, phần gọi ngân hàng tách thành `BankCreditStep` cho cả lần đầu lẫn chi lại.

**Công nghệ:** Java 21, Spring Boot 3.5, PostgreSQL 16, Flyway, Micrometer, Prometheus, Testcontainers. Không thêm thư viện.

**Trạng thái:** chờ Thien duyệt.

**Thiết kế (duyệt 29/12/2026):** [2026-12-29-payout-retry-design.md](2026-12-29-payout-retry-design.md).

**Phạm vi:** chỉ PR 1, nhánh `feat/payment-payout-retry`. Nút "Chi lại" trên trang web (PR 2) có kế hoạch riêng sau khi frontend mới vào `main`.

## Ràng buộc chung

- Không sửa migration đã có trên `main`, `.avsc`, Policy, AI hay `services/api-gateway/src/main/resources/static` (phiên khác đang làm lại trang web).
- `V11` phải chạy được với bản Payment liền trước (ADR-0021): cột mới cho phép NULL, câu `INSERT` cũ vẫn chèn được.
- Không gọi ngân hàng trong transaction. Không tự gửi lại lệnh ghi có. `UNKNOWN` không bao giờ chi lại được.
- Response, log và nhãn số liệu không có tài khoản nhận, không có `requested_by`.
- Giờ lấy từ `Clock`, cắt về micro giây như `ExecuteDisbursementService`. ID lấy từ `IdGenerator`.
- Javadoc, ADR, runbook: tiếng Việt. README, `summary` của cảnh báo, commit message: tiếng Anh.
- Mỗi test phải thấy đỏ đúng lý do trước khi viết code. Lệnh chạy lâu hơn 2 phút thì chạy nền. Không chạy hai lượt Maven cùng lúc với AI (máy 15,7 GB RAM).
- Không đụng container, volume hay project Compose của Thien.
- Commit theo Conventional Commits, kết thúc bằng dòng `Co-Authored-By` của phiên. Duyệt kế hoạch này là cho phép commit ở máy. **Push và mở PR phải hỏi Thien riêng.**

Viết tắt dùng bên dưới, chạy từ gốc repo:

- `UNIT <A,B>` = `mvn -B -q -f services/payment-service/pom.xml test "-Dtest=<A,B>"`
- `IT <A,B>` = `mvn -B -q -f services/payment-service/pom.xml verify "-Dtest=NoUnitTest" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dit.test=<A,B>"`

## Trọng tâm review

1. **Bấm trên trang cũ:** hồ sơ đã chi lại hai lần, người dùng còn mở trang của lần thất bại đầu tiên và bấm lại. Phải nhận lại lệnh đã sinh ra từ lần đó, không có lệnh mới (Task 3).
2. **Lỗi sau khi ngân hàng đã chi:** ngân hàng ghi có xong thì TX2 hỏng (database rớt). Người dùng thấy lỗi 500 và bấm lại: phải nhận 202 với lệnh đang `PROCESSING`, không chi thêm (Task 3).
3. **Hai việc xảy ra cùng lúc:** kế toán chạy câu SQL chi tay đúng lúc người khác bấm nút. Chỉ một bên được, bên kia biết mình không được chuyển tiền (Task 5).
4. **Token lạ:** `sub` thiếu, rỗng hoặc dài hơn 64 ký tự thì trả 400, không phải 500 do vượt độ dài cột (Task 4).
5. **Dữ liệu có sẵn:** database đã có lệnh `FAILED` từ trước `V11`. Migration phải chạy qua, và cảnh báo bật ngay cho các lệnh đó (Task 1, Task 5).

---

### Task 1: `V11` và câu `INSERT` không ném lỗi khi trùng

**Files:**
- Tạo: `services/payment-service/src/main/resources/db/migration/V11__disbursement_retry.sql`
- Sửa: `.../adapter/out/persistence/JdbcDisbursementPersistenceAdapter.java` (hằng `INSERT_IF_ABSENT`), Javadoc của `DisbursementPersistencePort.insertIfAbsent`
- Test: `.../config/MigrateDatabaseIT.java`, `.../application/service/ExecuteDisbursementIT.java`, tạo `.../adapter/out/persistence/DisbursementConstraintsIT.java`

**Interfaces:**
- Produces: cột `retry_of UUID`, `requested_by VARCHAR(64)`; khóa `retry:{id lệnh thất bại}`; `insertIfAbsent` trả rỗng khi trùng **bất kỳ** unique index nào.

- [ ] **Bước 1: viết `V11` đúng như mục 4.2 của thiết kế** (hai cột, hai `CHECK`, `uq_disbursement_active_per_claim`, `ix_disbursement_failed`, `ix_disbursement_claim`), kèm comment ngắn vì sao không dùng `CONCURRENTLY` (bảng nhỏ, một dòng mỗi hồ sơ được duyệt). Sửa `MigrateDatabaseIT` thành `isEqualTo("11")`.

- [ ] **Bước 2: viết test ca đồng thời trong `ExecuteDisbursementIT`**

```java
@Test
@DisplayName("20 claim, mỗi claim 10 sự kiện cùng lúc: không luồng nào nhận lỗi trùng khóa, mỗi claim một lệnh chi")
void shouldNotFailAnyDeliveryWhenManyClaimsRace()
```

Mỗi claim thả 10 luồng bằng một `CountDownLatch` riêng. Assert: 200 lần gọi đều trả `DisbursementResult` (không `DuplicateKeyException`), 20 dòng `disbursement`, mỗi `claim_id` một dòng.

- [ ] **Bước 3: chạy để thấy đỏ**

Chạy: `IT ExecuteDisbursementIT`
Mong đợi: test mới đỏ với `DuplicateKeyException` có tên `uq_disbursement_active_per_claim`. Đo ở mục 7.1 của thiết kế: 40-48% số hồ sơ dính lỗi, nên cả 20 claim cùng thoát gần như không thể xảy ra.

- [ ] **Bước 4: đổi `INSERT_IF_ABSENT` thành `ON CONFLICT DO NOTHING`** (không nêu cột) và sửa comment: mọi xung đột unique đều trả rỗng, use case đọc lại theo khóa và ném `IllegalStateException` nếu không thấy, nên xung đột lạ không bị nuốt.

- [ ] **Bước 5: viết `DisbursementConstraintsIT`** (chèn bằng `JdbcTemplate`, không qua adapter)

| Test | Assert |
| --- | --- |
| `shouldRejectSecondActivePayoutForSameClaim` | Đã có lệnh `SUCCEEDED`; chèn lệnh `retry:` cho cùng claim → `DuplicateKeyException` có `uq_disbursement_active_per_claim`. Lặp với `PENDING`, `PROCESSING`, `UNKNOWN` |
| `shouldAllowNewPayoutAfterFailedOne` | Chỉ có lệnh `FAILED` → chèn lệnh `retry:` được |
| `shouldRejectSecondRetryOfSameFailedPayout` | Hai lệnh cùng `retry_of`, lệnh đầu đã `FAILED` → `uq_disbursement_idempotency` |
| `shouldRejectRetryWithoutRequesterOrWithWrongKey` | `ck_disbursement_requested_by`, `ck_disbursement_key` |
| `shouldAcceptInsertOfPreviousVersion` | Câu `INSERT ... ON CONFLICT (idempotency_key) DO NOTHING` chép nguyên từ bản trước vẫn chèn được một dòng |

- [ ] **Bước 6: thêm vào `MigrateDatabaseIT` test `shouldAddRetryColumnsToExistingPayouts`:** Flyway dừng ở version 10, chèn một lệnh `FAILED` và một lệnh `SUCCEEDED`, chạy `MigrateDatabase`, cả hai dòng còn nguyên và `retry_of` là NULL. Dùng một database riêng trong cùng container, theo mẫu `shouldUpgradeDatabaseThatAlreadyHoldsSelfApprovedClaims` của Policy.

- [ ] **Bước 7: chạy lại**

Chạy: `IT ExecuteDisbursementIT,DisbursementConstraintsIT,MigrateDatabaseIT`
Mong đợi: xanh hết.

- [ ] **Bước 8: commit** `feat(payment): allow one active payout per claim instead of one payout`

### Task 2: lệnh chi lại trong domain và persistence

**Files:**
- Sửa: `domain/model/Disbursement.java`, `adapter/out/persistence/JdbcDisbursementPersistenceAdapter.java`, `application/port/out/DisbursementPersistencePort.java`
- Tạo: `domain/exception/DisbursementNotRetryableException.java`
- Test: `domain/model/DisbursementTest.java`, `adapter/out/persistence/DisbursementConstraintsIT.java`

**Interfaces:**
- Produces:
  - `Disbursement` có thêm hai thành phần ngay sau `sourceEventId`: `UUID retryOf`, `String requestedBy`
  - `Disbursement retry(UUID newId, String requestedBy, Instant now)`
  - `static String retryKeyOf(UUID failedId)` → `"retry:" + failedId`; `idempotencyKey()` chọn khóa theo `retryOf`
  - `DisbursementNotRetryableException(UUID id, DisbursementStatus status)`
  - `List<Disbursement> DisbursementPersistencePort.findByClaimId(String claimId)`, mới nhất trước (`created_at DESC, id DESC`)

- [ ] **Bước 1: viết test trong `DisbursementTest`**

```java
@Test
void shouldStartRetryAsNewPendingInstructionWithSamePayout() {
    Disbursement failed = processing().markFailed("ACCOUNT_BLOCKED", "blocked", LATER);
    Disbursement retry = failed.retry(NEW_ID, "reviewer-sub", MUCH_LATER);

    assertThat(retry.id()).isEqualTo(NEW_ID);
    assertThat(retry.payout()).isEqualTo(failed.payout());
    assertThat(retry.sourceEventId()).isEqualTo(failed.sourceEventId());
    assertThat(retry.status()).isEqualTo(DisbursementStatus.PENDING);
    assertThat(retry.retryOf()).isEqualTo(failed.id());
    assertThat(retry.requestedBy()).isEqualTo("reviewer-sub");
    assertThat(retry.idempotencyKey()).isEqualTo("retry:" + failed.id());
    assertThat(retry.version()).isNull();
    assertThat(retry.creditInstructionExpiresAt()).isEqualTo(MUCH_LATER.plus(Duration.ofMinutes(2)));
}

@ParameterizedTest
@EnumSource(value = DisbursementStatus.class, names = "FAILED", mode = EnumSource.Mode.EXCLUDE)
void shouldRefuseToRetryAnythingButFailed(DisbursementStatus status)   // DisbursementNotRetryableException
```

Thêm: constructor ném `IllegalStateException` khi chỉ có một trong hai `retryOf`, `requestedBy`; `retry` ném `IllegalArgumentException` khi `requestedBy` rỗng hoặc dài hơn 64; `toString` không có `requestedBy`.

- [ ] **Bước 2: chạy để thấy đỏ.** `UNIT DisbursementTest`, mong đợi: không biên dịch được vì thiếu `retry`.
- [ ] **Bước 3: hiện thực domain.** `initiate` truyền NULL cho hai thành phần mới; `transition` và `withVersion` giữ nguyên hai giá trị.
- [ ] **Bước 4: viết test adapter trong `DisbursementConstraintsIT`:** `shouldStoreAndListEveryPayoutOfClaimNewestFirst`: chèn lệnh đầu, chuyển `FAILED`, chèn `retry(...)` qua `insertIfAbsent`; `findByClaimId` trả hai lệnh, phần tử đầu có `retryOf` và `requestedBy` đúng; `findByIdempotencyKey(retryKeyOf(id))` đọc lại được.
- [ ] **Bước 5: chạy để thấy đỏ,** rồi thêm hai cột vào `COLUMNS`, `INSERT_IF_ABSENT`, `toDomain` và viết `findByClaimId`.
- [ ] **Bước 6: chạy lại.** `UNIT DisbursementTest,ExecuteDisbursementServiceTest,ArchitectureTest` rồi `IT DisbursementConstraintsIT,ExecuteDisbursementIT`, mong đợi: xanh.
- [ ] **Bước 7: commit** `feat(payment): model a payout retry as a new instruction`

### Task 3: use case chi lại

**Files:**
- Tạo: `application/service/BankCreditStep.java`, `application/service/RetryDisbursementService.java`, `application/command/RetryDisbursementCommand.java`, `application/port/in/RetryDisbursementUseCase.java`, `application/port/in/RetryDisbursementResult.java`
- Sửa: `application/service/ExecuteDisbursementService.java`, `config/PaymentConfig.java`
- Test: tạo `DisbursementFakes.java` (chuyển `FakeTx`, `FakeInbox`, `FakeBank`, `FakeDisbursements` từ `ExecuteDisbursementServiceTest`), `RetryDisbursementServiceTest.java`, `RetryDisbursementIT.java`

**Interfaces:**
- Consumes: Task 2.
- Produces:

```java
final class BankCreditStep {                                   // package-private, khuôn BankDebitStep
    BankCreditStep(DisbursementPersistencePort disbursements, CoreBankPort coreBank, Clock clock)
    BankCreditOutcome callBank(Disbursement processing)        // ngoài transaction, một lần, mọi lỗi → Unknown
    Disbursement complete(Disbursement processing, BankCreditOutcome outcome)   // trong TX2 của caller
}
public record RetryDisbursementCommand(UUID failedDisbursementId, String requestedBy)
public interface RetryDisbursementUseCase { RetryDisbursementResult retry(RetryDisbursementCommand command); }
public sealed interface RetryDisbursementResult {
    record Processed(DisbursementView disbursement, boolean replayed) implements RetryDisbursementResult {}
    record NotFound() implements RetryDisbursementResult {}
    record Rejected(Reason reason) implements RetryDisbursementResult {}
    enum Reason { CLAIM_ALREADY_PAID, PAYOUT_IN_PROGRESS }
}
```

- [ ] **Bước 1: tách `BankCreditStep`** từ `callBank` và `complete` của `ExecuteDisbursementService`, constructor của service giữ nguyên. Chuyển fake sang `DisbursementFakes`; `FakeDisbursements.insertIfAbsent` cũng trả rỗng khi claim đã có lệnh khác `FAILED`.
- [ ] **Bước 2: chạy** `UNIT ExecuteDisbursementServiceTest`, mong đợi: xanh, không sửa assertion nào.
- [ ] **Bước 3: viết `RetryDisbursementServiceTest`**

| Test | Assert |
| --- | --- |
| `shouldCreditOnceWithNewInstructionOutsideTransaction` | `externalRef` là id mới, khác id thất bại; tài khoản, số tiền như cũ; `calledInsideTransaction` sai; `replayed` sai |
| `shouldReturnExistingRetryWithoutCallingBank` | Gọi lần hai: cùng id, `replayed` đúng, `bank.calls` vẫn 1 |
| `shouldReturnWinnerWhenAnotherRetryCommitsFirst` | Đặt `concurrentWinner`: trả lệnh của bên thắng, `bank.calls` rỗng |
| `shouldRejectUnlessFailed` | `SUCCEEDED` → `CLAIM_ALREADY_PAID`; `PENDING`, `PROCESSING`, `UNKNOWN` → `PAYOUT_IN_PROGRESS`; `bank.calls` rỗng |
| `shouldReturnNotFoundForUnknownId` | `NotFound` |
| `shouldLeaveRetryUnknownWhenBankThrows` | `UNKNOWN`; chi lại chính lệnh đó → `PAYOUT_IN_PROGRESS`, `bank.calls` là 1 |
| `shouldRetryFailedRetryAndKeepOldPageHarmless` | A `FAILED` → B `FAILED` → C `SUCCEEDED`; chi lại A trả B, không gọi ngân hàng (trọng tâm 1) |
| `shouldNotCreditAgainWhenSavingResultFailed` | TX2 ném lỗi sau khi ngân hàng đã ghi có; gọi lại trả lệnh `PROCESSING`, `replayed` đúng, `bank.calls` là 1 (trọng tâm 2) |

- [ ] **Bước 4: chạy để thấy đỏ,** rồi viết `RetryDisbursementService(disbursements, coreBank, ids, clock, tx, readTx)` theo mục 4.3 của thiết kế. Chèn thất bại mà không đọc được theo `retryKeyOf` thì ném `IllegalStateException`. Log chỉ có id lệnh mới, id lệnh cũ, `claimId`, trạng thái.
- [ ] **Bước 5: nối bean** `retryDisbursementUseCase` trong `PaymentConfig`, cạnh `executeDisbursementUseCase`.
- [ ] **Bước 6: viết `RetryDisbursementIT`** (PostgreSQL và ngân hàng giả lập thật; `@MockitoSpyBean CoreBankPort` như `DisbursementReconciliationIT`)

| Test | Assert |
| --- | --- |
| `shouldCreditOnceWhenFiftyPeopleRetryTogether` | Tài khoản `FROZEN` → `FAILED` → mở khóa → 50 luồng: một id duy nhất, đúng một lần `replayed` sai, số dư tăng một lần, một `credit_request` thành công, một bút toán |
| `shouldSettleLostRetryResponseByReconciliation` | Chi lại mất phản hồi → `UNKNOWN` → chi lại tiếp bị `PAYOUT_IN_PROGRESS` → đối soát chốt `SUCCEEDED`, số dư tăng một lần |
| `shouldNotPayAgainWhenApprovalIsRedeliveredAfterRetry` | Sau chi lại thành công, phát lại `ClaimApproved` (cùng và khác `eventId`): số dư không đổi |

- [ ] **Bước 7: chạy** `UNIT RetryDisbursementServiceTest,ExecuteDisbursementServiceTest,ArchitectureTest`, rồi `IT RetryDisbursementIT,DisbursementReconciliationIT,DisbursementBankTimeoutIT`, mong đợi: xanh.
- [ ] **Bước 8: bỏ thử từng lớp chặn** (sửa tạm rồi trả lại, không commit): bỏ `uq_disbursement_active_per_claim` khỏi `V11` → `shouldRejectSecondActivePayoutForSameClaim` đỏ; đổi khóa `retry:` thành ngẫu nhiên trong `V11` và domain → ca 50 luồng vẫn chỉ chi một lần nhờ index mới, nhưng test đỏ vì có luồng nhận lỗi. Ghi kết quả vào mô tả PR.
- [ ] **Bước 9: commit** `feat(payment): retry a failed claim payout without paying twice`

### Task 4: API

**Files:**
- Sửa: `adapter/in/web/DisbursementController.java`, `application/port/in/{GetDisbursementQuery,DisbursementView}.java`, `application/service/GetDisbursementService.java`, `infrastructure/security/SecurityConfig.java`, `contracts/openapi/payment.yaml`
- Test: tạo `adapter/in/web/RetryDisbursementApiIT.java`; `ClaimSupportApiIT` giữ nguyên

**Interfaces:**
- Consumes: `RetryDisbursementUseCase`, `findByClaimId`.
- Produces: `List<DisbursementView> GetDisbursementQuery.findByClaimId(String)`; `DisbursementView` và response có thêm `UUID retryOf`.

- [ ] **Bước 1: viết `RetryDisbursementApiIT`** (MockMvc, JWT giả)

| Gọi `POST /v1/disbursements/{id}/retry` | Mong đợi |
| --- | --- |
| Không token | 401 |
| `claims:submit`; `claims:approve:auto`; `payments:collect` | 403, không có dòng mới trong `disbursement` |
| `claims:approve`, id không có | 404 `DISBURSEMENT_NOT_FOUND` |
| `claims:approve`, id không phải UUID | 400 |
| `sub` thiếu, hoặc dài 65 ký tự | 400 `INVALID_CLIENT` (trọng tâm 4) |
| Lệnh `SUCCEEDED` / `UNKNOWN` | 409 `CLAIM_ALREADY_PAID` / 409 `PAYOUT_IN_PROGRESS` |
| Lệnh `FAILED`, tài khoản đã mở khóa | 201, `status` là `SUCCEEDED`, `retryOf` là id cũ, `Idempotent-Replayed: false`; `requested_by` trong DB bằng `sub`; body không có `requestedBy`, `payoutAccountRef` |
| Gọi lại lần hai | 201, cùng `id`, `Idempotent-Replayed: true` |
| Ngân hàng mất phản hồi | 202, `status` là `UNKNOWN` |

Và `GET ?claimId=` sau đó: hai phần tử, `items[0]` là lệnh chi lại, `items[1].status` là `FAILED`, `items[1].retryOf` là null.

- [ ] **Bước 2: chạy để thấy đỏ.** `IT RetryDisbursementApiIT`, mong đợi: các ca đỏ vì chưa có endpoint.
- [ ] **Bước 3: hiện thực.** Mã HTTP theo trạng thái: trạng thái cuối → 201, còn lại → 202, áp cho cả lần trả lại lệnh cũ. Không có header `Location` (chưa có endpoint đọc theo id). `sub` kiểm ở controller, không dùng `azp` vì cần biết người chứ không phải ứng dụng.
- [ ] **Bước 4: chạy lại khi CHƯA thêm luật vào `SecurityConfig`,** mong đợi: đúng các ca 403 đỏ (đang nhận 201 hoặc 404). Đây là bằng chứng test giữ được lỗ hổng đó. Rồi thêm `requestMatchers(HttpMethod.POST, "/v1/disbursements/**").hasAuthority(SCOPE_CLAIMS_APPROVE)` và cập nhật Javadoc.
- [ ] **Bước 5: sửa `contracts/openapi/payment.yaml`:** endpoint mới với 201, 202, 400, 401, 403, 404, 409; `Disbursement.retryOf`; bỏ `maxItems: 1`, sửa `summary` thành mọi lần chi, mới nhất trước; phần mở đầu ghi ngoại lệ không dùng `Idempotency-Key` cùng lý do; danh sách scope.
- [ ] **Bước 6: chạy** `IT RetryDisbursementApiIT,ClaimSupportApiIT,PaymentApiIT`, mong đợi: xanh.
- [ ] **Bước 7: commit** `feat(payment): add an endpoint to retry a failed payout`

### Task 5: cảnh báo và chi tay

**Files:**
- Sửa: `infrastructure/observability/StuckPaymentMetrics.java`, `infra/observability/prometheus/{prometheus.yml,rules/insurbank.yml,tests/insurbank_test.yml}`, `infra/observability/grafana/dashboards/money-flow.json`, `docs/runbook-alerts.md`, `.github/workflows/payment-ci.yml`
- Test: `MonitoringContractIT.java`, tạo `infrastructure/observability/FailedPayoutMetricsIT.java`, `application/service/ManualPayoutRunbookIT.java`

**Interfaces:**
- Produces: gauge `payment.disbursement.failed.unresolved` (Prometheus: `payment_disbursement_failed_unresolved`), cảnh báo `ClaimPayoutFailed`.

- [ ] **Bước 1: viết `FailedPayoutMetricsIT`:** đo chênh lệch chứ không đo giá trị tuyệt đối (database dùng chung giữa các IT): lệnh `FAILED` → tăng 1; chi lại lại thất bại → vẫn tăng 1; chi lại thành công → về mức đầu. Thêm gauge mới vào danh sách NaN của `shouldAnswerScrapeInTimeWhenDatabaseHangs` và danh sách tên số liệu.
- [ ] **Bước 2: chạy để thấy đỏ,** rồi thêm gauge vào `StuckPaymentMetrics`, lỗi DB trả NaN:

```sql
SELECT count(*) FROM payment.disbursement f
WHERE f.status = 'FAILED'
  AND NOT EXISTS (SELECT 1 FROM payment.disbursement r WHERE r.idempotency_key = 'retry:' || f.id)
```

- [ ] **Bước 3: chạy** `IT FailedPayoutMetricsIT,MonitoringContractIT`. Lần scrape khi DB treo phải dưới 14 giây (dự kiến khoảng 12). Nếu vượt 13 giây thì **không** nâng `scrape_timeout` (đã sát `scrape_interval` 15 giây); gộp hai câu đọc bảng `disbursement` thành một và ghi lại ở PR.
- [ ] **Bước 4: viết ca `promtool` trước** trong `insurbank_test.yml`: giá trị 2 trong 1 phút → `ClaimPayoutFailed` bật, một cảnh báo dù hai pod cùng báo; `0 1 1 0 0` (xử lý xong dưới 1 phút) → không bật; đang bật rồi về 0 → tắt; gauge NaN → `BusinessMetricUnreadable` bật. Chạy `make observability-test`, mong đợi: đỏ.
- [ ] **Bước 5: thêm rule,** đặt sau `PaymentReconciliationLate`, và thêm số liệu này vào `BusinessMetricUnreadable`:

```yaml
- alert: ClaimPayoutFailed
  expr: max by (job) (payment_disbursement_failed_unresolved) > 0
  for: 1m
  labels: { severity: warning }
  annotations:
    summary: "Failed claim payouts that nobody has handled yet: {{ $value }}"
    runbook: docs/runbook-alerts.md#claimpayoutfailed
```

- [ ] **Bước 6: dashboard:** thêm ô `stat` "Failed payouts to handle" (`max(payment_disbursement_failed_unresolved)`, từ 1 trở lên màu cảnh báo, NaN hiện "No data"), hàng `y=6` từ ba ô rộng 8 thành bốn ô rộng 6. Sửa comment ở `prometheus.yml`: Payment có bốn gauge, 12 giây.
- [ ] **Bước 7: viết mục `## ClaimPayoutFailed` trong runbook,** cùng bốn ý như các mục khác, gồm câu SQL liệt kê lệnh chưa xử lý, bảng `failure_code` → việc cần làm (`ACCOUNT_BLOCKED`: chờ khách xác nhận đã mở khóa; `ACCOUNT_NOT_FOUND`: chi lại sẽ lại thất bại, phải chi tay; `BANK_NOT_RECEIVED`: chi lại được ngay), và phần chi tay. Câu SQL chi tay, đã chạy thử bằng `psql`:

```sql
\set failed_id '<id của lần chi FAILED mới nhất>'
\set voucher '<số phiếu chi>'
\set operator '<mã nhân viên>'
WITH paid AS (
  INSERT INTO payment.disbursement
      (id, claim_id, idempotency_key, policy_id, source_event_id, payout_account_ref, amount, currency,
       status, bank_reference, retry_of, requested_by, created_at, updated_at, completed_at)
  SELECT gen_random_uuid(), claim_id, 'retry:' || id, policy_id, source_event_id, payout_account_ref, amount, currency,
         'SUCCEEDED', :'voucher', id, :'operator', now(), now(), now()
  FROM payment.disbursement WHERE id = :'failed_id'::uuid AND status = 'FAILED'
  RETURNING id, claim_id, amount, currency
), logged AS (
  INSERT INTO payment.disbursement_status_history (disbursement_id, from_status, to_status, detail, changed_at)
  SELECT id, NULL, 'SUCCEEDED', jsonb_build_object('manualVoucher', :'voucher'), now() FROM paid
)
SELECT claim_id, amount, currency FROM paid;
```

Runbook ghi rõ: **chỉ chuyển tiền khi câu này trả đúng một dòng, và chuyển đúng số tiền nó in ra.** Báo trùng khóa hoặc trả 0 dòng nghĩa là đã có người xử lý. Chuyển tay bị lỗi thì giữ nguyên dòng này và chuyển tay lại: hồ sơ đã được đánh dấu là chi tay, nút chi lại không còn dùng được. `gen_random_uuid()` thay cho UUIDv7 vì PostgreSQL 16 không có hàm đó và id này không gửi cho ngân hàng.

- [ ] **Bước 8: viết `ManualPayoutRunbookIT`:** đọc khối `sql` có `manualVoucher` từ `docs/runbook-alerts.md`, bỏ các dòng `\set`, thay `:'tên'` bằng giá trị có nháy, rồi chạy. Ca 1: trả một dòng đúng số tiền; bấm chi lại sau đó nhận lại đúng lệnh chi tay, ngân hàng không được gọi; gauge về mức đầu. Ca 2: người khác bấm chi lại trước → câu SQL ném `DuplicateKeyException` (trọng tâm 3). Ca 3: lệnh `SUCCEEDED` → 0 dòng. Sửa thử một chữ trong runbook để thấy test đỏ rồi trả lại.
- [ ] **Bước 9: thêm `docs/runbook-alerts.md` vào hai danh sách `paths`** của `payment-ci.yml`: sửa runbook mà CI của Payment không chạy thì test trên vô nghĩa.
- [ ] **Bước 10: chạy** `make observability-test` và `IT FailedPayoutMetricsIT,ManualPayoutRunbookIT,MonitoringContractIT`, mong đợi: xanh.
- [ ] **Bước 11: commit** `feat(payment): alert on failed payouts and document paying by hand`

### Task 6: end-to-end

**Files:**
- Sửa: `tests/e2e/src/test/java/com/insurbank/e2e/{E2eEnvironment,ClaimPayoutEndToEndIT}.java`

**Interfaces:**
- Produces: `List<URI> E2eEnvironment.paymentUrls()`, cùng kiểu `policyUrls()`.

- [ ] **Bước 1: viết `shouldPayBlockedAccountAfterRetryFromEitherPod`:** khóa tài khoản (`FROZEN`) → duyệt 8.000.000 qua Policy → chờ `["FAILED"]` → token `claims:submit` gọi chi lại nhận 403 → mở khóa → 10 request chi lại xen kẽ hai pod Payment bằng token `claims:approve`. Assert: mọi response 201 hoặc 202 với cùng một `id`; chờ `["FAILED", "SUCCEEDED"]`; `assertCreditedExactly(insured, 1, số dư đầu + 8.000.000)`; hạn mức đã dùng ở Policy vẫn là 8.000.000.
- [ ] **Bước 2: chạy** `make e2e` (nền), mong đợi: xanh toàn bộ, gồm cả kịch bản cũ.
- [ ] **Bước 3: commit** `test(e2e): retry a refused claim payout through both payment pods`

### Task 7: ADR và tài liệu

- [ ] **Bước 1: viết `docs/adr/0023-retry-failed-claim-payouts.md`** theo mẫu ADR hiện có, gồm: mỗi hồ sơ một lệnh chi chưa thất bại; lệnh mới thay vì mở lại lệnh cũ; ngoại lệ `Idempotency-Key`; chi lại không vi phạm bốn mắt (ADR-0022); ghi trước rồi mới chi tay; phương án B, C và lý do không chọn. Thêm vào `docs/adr/README.md` (tiếng Anh).
- [ ] **Bước 2: sửa các chỗ đang nói khác:**

| File | Sửa |
| --- | --- |
| `CLAUDE.md` gốc | Migration tiếp theo của Payment là `V12`; ngoại lệ ở quy tắc `Idempotency-Key`; dòng `tests/e2e` thêm kịch bản |
| `services/payment-service/CLAUDE.md` | Bảng chi bồi thường, câu "`FAILED` không tự tạo lệnh mới", số liệu, API, migration, test |
| `docs/database-schema.md` | `V11`, bảng ràng buộc, quan hệ `CLAIM` với `DISBURSEMENT` thành một-nhiều |
| `docs/architecture.md` | Mục giám sát, và câu Q2 đang ghi bảng chi trả "thiết kế ở Tuần 6" |
| `README.md` gốc (tiếng Anh) | Mục "Not fully automatic": một khoản chi bị từ chối thì có cảnh báo và người duyệt chi lại được |
| `services/payment-service/README.md` (tiếng Anh) | Endpoint, scope, luồng chi, số liệu, migration |
| Javadoc | `Disbursement`, `DisbursementController`, `GetDisbursementService`, `ExecuteDisbursementService`, `ExecuteDisbursementCommand`: "mỗi claim một lệnh chi" thành "một lệnh chi còn hiệu lực" |

- [ ] **Bước 3: kiểm** link nội bộ đều tồn tại, `git diff --check` sạch, `grep -rn "tối đa một lệnh chi\|chỉ có một lệnh chi" --include=*.java --include=*.md` chỉ còn trong `V8` và `docs/plans`.
- [ ] **Bước 4: commit** `docs(payment): record how failed payouts are retried (ADR-0023)`

## Kết thúc PR 1

- [ ] `mvn -B -f services/payment-service/pom.xml verify` xanh (chạy nền), rồi `make observability-test`, `make contracts-test`, `make image-smoke SERVICE=payment-service`. Chạy lần lượt, không song song.
- [ ] Máy dùng JDK 25, dự án dùng 21: chạy lại các IT mới trong image JDK 21, hoặc ghi rõ trong PR là chờ CI.
- [ ] **Dùng thử thật:** chạy Payment với profile `local` trên hạ tầng riêng, khóa tài khoản, tạo lệnh `FAILED`, thấy `ClaimPayoutFailed` bật ở Prometheus, chi lại bằng `curl`, thấy cảnh báo tắt.
- [ ] Một reviewer độc lập xem toàn bộ diff theo mục "Trọng tâm review"; sửa lỗi quan trọng, mỗi lỗi có test đỏ trước.
- [ ] Mô tả PR (tiếng Việt): làm gì, vì sao, cách kiểm chứng, kết quả bỏ thử từng index, ba ghi chú phỏng vấn ở mục 9 của thiết kế.
- [ ] Hỏi Thien trước khi push và mở PR.
