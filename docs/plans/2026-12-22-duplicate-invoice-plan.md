# Kế hoạch triển khai: chống chi trùng hóa đơn (phương án B)

> **Cho agent thực thi:** BẮT BUỘC dùng sub-skill `superpowers:subagent-driven-development` hoặc `superpowers:executing-plans` để làm từng task. Các bước dùng checkbox (`- [ ]`).

**Mục tiêu:** một hóa đơn có tối đa một claim `APPROVED` trên toàn hệ thống, và người duyệt thấy vì sao hồ sơ nộp lại bị chặn.

**Kiến trúc:** Policy đọc định danh hóa đơn từ kết quả OCR của AI, lưu dưới dạng dấu vân tay SHA-256. Partial unique index trên `policy.claim` chặn tiền ở mọi kênh. `history.duplicateOfClaimId` gửi sang AI chỉ để giải thích.

**Công nghệ:** Java 21, Spring Boot 3.5, JdbcTemplate, Flyway, PostgreSQL 16, JUnit 5 + AssertJ, Testcontainers; JavaScript thuần (Gateway); Python 3.12 (chỉ bộ sinh ảnh, PR 2).

**Thiết kế (duyệt 22/12/2026):** [2026-12-22-duplicate-invoice-design.md](2026-12-22-duplicate-invoice-design.md). Kế hoạch không lặp lại lý do; "mục X" là mục trong bản thiết kế.

**Viết tắt:** `P` = `services/policy-service/src/main/java/com/insurbank/policy`, `T` = `services/policy-service/src/test/java/com/insurbank/policy`, `E` = `tests/e2e/src/test/java/com/insurbank/e2e`, `W` = `services/api-gateway/src/main/resources/static`.

## Ràng buộc chung

- Hexagonal: `domain` là Java thuần. `ArchitectureTest` phải xanh.
- Không ghi mã số thuế, ký hiệu, số hóa đơn hay giá trị băm vào log, thông báo lỗi, API. `detail` của lỗi chỉ nêu mã claim. Policy không lưu JSON OCR.
- Không gọi AI/Payment trong transaction. Không gửi Kafka trực tiếp.
- Migration: đúng một file `V7__claim_invoice_fingerprint.sql`, DDL chép từ mục 4.2. Nó viết dần ở Task 2 và 3, **bất biến từ lúc PR 1 lên `main`**. Không sửa V1-V6. Trước khi Task 3 xong, không chạy bản V7 dở trên DB local (Flyway sẽ báo sai checksum); IT dùng container mới nên không ảnh hưởng.
- AI Service không đổi code sản phẩm. Avro không đổi.
- Không có cờ bỏ qua kiểm trùng ở bất kỳ đâu.
- Comment, Javadoc, ADR tiếng Việt; README tiếng Anh; tên và commit tiếng Anh. Commit kết thúc bằng dòng `Co-Authored-By` của phiên.
- Mỗi task kết thúc với `mvn -B -f services/policy-service/pom.xml test` xanh (trừ task không đụng Java). Chạy một phần IT:

  ```bash
  mvn -B -f services/policy-service/pom.xml verify -Dtest=NoUnitTest -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='ClaimSubmissionIT'
  ```

- Hai lệnh Maven không chung thư mục `target` thì chạy song song được; chung thì không.
- Duyệt kế hoạch này là cho phép commit cục bộ. **Push và mở PR phải hỏi Thien riêng.**

## Trọng tâm review

Năm tình huống thiết kế ngụ ý nhưng bảng test ở mục 6 chưa nêu. Test nằm ở task sở hữu:

1. **OCR trả JSON `null`, hoặc AI đã dọn kết quả (`result: null`):** phải thành `MISSING`, không thành chuỗi `"null"` rồi đem băm (Task 1, 2). Nếu sai, mọi phiếu viết tay "trùng" nhau.
2. **Record bị in vào log hoặc exception:** `toString()` mặc định của record sẽ in giá trị băm (Task 1).
3. **Hồ sơ `ASSESSING` có từ trước V7 mà OCR trả `PENDING`:** `waitForOcr` đòi `OCR_PENDING` nên sẽ ném lỗi, hồ sơ kẹt vòng lặp (Task 2).
4. **Người duyệt nhận 422 `DUPLICATE_INVOICE` rồi bấm Từ chối:** phải từ chối được (Task 4).
5. **Xem hồ sơ đã thắng:** không được hiện nó trùng với chính nó (Task 4).

## Số liệu dùng chung trong test

| Giá trị | Kết quả mong đợi |
| --- | --- |
| `of("0319000233", "1C26TSM", "60862399")` | `cb2b7e5e69440931797ca13f7250140283273d9b9f4d38d9807801fc8ff7ba81` |
| `assessKey` của request mẫu ở Task 4, không trùng | `claim:CLM-2026-0000000AA55:assess:0191292e9ec2f893` (lấy từ code hiện tại) |
| Cùng request, trùng với `CLM-2026-0000000BB66` | `claim:CLM-2026-0000000AA55:assess:ba1ae56d1951b660` |

---

## PR 1: `feat/policy-duplicate-invoice`

Trước Task 1: `git fetch origin && git switch -c feat/policy-duplicate-invoice origin/main`. Hai file kế hoạch chưa commit sẽ đi theo; commit chúng: `docs(plans): add duplicate invoice design and plan`.

### Task 1: định danh hóa đơn trong domain

**Files:**

- Create: `P/domain/model/InvoiceFingerprint.java`, `InvoiceCheck.java`, `InvoiceIdentity.java`
- Test: `T/domain/model/InvoiceIdentityTest.java`

**Interfaces, Produces:**

```java
public record InvoiceFingerprint(String value) {                      // 64 ký tự hex thường, sai dạng thì IllegalArgumentException
    public static Optional<InvoiceFingerprint> of(String sellerTaxCode, String symbol, String number);
}
public enum InvoiceCheck { VERIFIED, UNVERIFIED, MISSING }
public record InvoiceIdentity(InvoiceCheck check, InvoiceFingerprint fingerprint) {  // MISSING khi và chỉ khi fingerprint == null
    public static InvoiceIdentity from(String sellerTaxCode, String symbol, String number, String verificationStatus);
}
```

- [ ] **Bước 1: viết test**

```java
@Test void shouldHashNormalizedTripleWithVersionPrefix() {
    assertThat(InvoiceFingerprint.of("0319000233", "1C26TSM", "60862399").orElseThrow().value())
            .isEqualTo("cb2b7e5e69440931797ca13f7250140283273d9b9f4d38d9807801fc8ff7ba81");
}
@Test void shouldIgnoreSpacingCaseDashesAndLeadingZeros() {
    assertThat(InvoiceFingerprint.of("0319000233-001", " 1c26-tsm ", "00012345"))
            .isEqualTo(InvoiceFingerprint.of("0319000233001", "1C26TSM", "12345"));
}
@Test void shouldKeepDifferentInvoicesApart()        // đổi lần lượt từng phần của bộ ba → ba giá trị khác nhau, khác bản gốc
@ParameterizedTest void shouldHaveNoFingerprintWhenAnyPartIsEmpty()   // từng phần nhận null, "", "  ", "---"; số hóa đơn thêm "0000" → Optional.empty()
@Test void shouldNotExposeValueInToString() {
    var fp = InvoiceFingerprint.of("0319000233", "1C26TSM", "60862399").orElseThrow();
    assertThat(fp.toString()).doesNotContain("cb2b7e5e");
    assertThat(new InvoiceIdentity(InvoiceCheck.VERIFIED, fp).toString()).doesNotContain("cb2b7e5e");
}
@ParameterizedTest void shouldMapLookupStatus()
    // VERIFIED → VERIFIED; MISMATCH, NOT_FOUND, UNAVAILABLE, NOT_ELIGIBLE, "LA_LAM", null → UNVERIFIED (đều có fingerprint)
@Test void shouldBeMissingWithoutNumberEvenWhenLookupSaysVerified()   // number = null, "VERIFIED" → MISSING, fingerprint null
@Test void shouldRejectInconsistentIdentity()        // (MISSING, fp) và (VERIFIED, null) → IllegalArgumentException
```

- [ ] **Bước 2:** `mvn -B -q -f services/policy-service/pom.xml test -Dtest=InvoiceIdentityTest` → lỗi biên dịch, chưa có class.
- [ ] **Bước 3: hiện thực** theo mục 4.1. Viết hoa bằng `Locale.ROOT` rồi mới lọc. "Chữ và số" là `[0-9A-Z]` ASCII, mã số thuế chỉ `[0-9]`. Bỏ số 0 đầu **sau khi** lọc.
- [ ] **Bước 4:** chạy lại lệnh bước 2 → PASS. Chạy thêm `-Dtest=ArchitectureTest` → PASS.
- [ ] **Bước 5: commit** `feat(policy): add invoice fingerprint and identity`.

### Task 2: đọc định danh từ OCR, chỉ hóa đơn đã xác minh mới tự duyệt

**Files:**

- Create: `services/policy-service/src/main/resources/db/migration/V7__claim_invoice_fingerprint.sql` (mới có phần `claim_submission`)
- Modify: `P/domain/model/ClaimSubmission.java`, `Assessment.java`; `P/application/port/out/InvoiceOcrPort.java`; `P/application/service/ProcessClaimSubmissionsService.java`; `P/adapter/out/ai/AiServiceClient.java`; `P/adapter/out/persistence/JdbcClaimSubmissionPersistenceAdapter.java`
- Test: `AssessmentTest`, `ClaimSubmissionTest`, `ProcessClaimSubmissionsServiceTest`, `FakeClaimServices`, `T/support/ServiceStubs.java`, `ClaimSubmissionIT`

**Interfaces:**

- Consumes: Task 1.
- Produces:
  - `ClaimSubmission.invoice()`: `InvoiceIdentity`, có thể `null`, đứng ngay sau `ocrJobId`; `ClaimSubmission withInvoice(InvoiceIdentity)` không đổi trạng thái.
  - `OcrJobState.Succeeded(InvoiceIdentity invoice)`.
  - `Assessment.route(BehaviorStatus behavior, InvoiceCheck invoice)`.
  - `ServiceStubs.TAX_CODE = "0319000233"`, `SYMBOL = "1C26TSM"`, `invoiceNo(UUID jobId)`, `ocrJobJson(UUID jobId, String status, String purgedAt, String invoiceNo, String verification)`.

- [ ] **Bước 1: test unit**

```java
// AssessmentTest: hồ sơ sạch (APPROVE, Fraud 0, PROVIDED)
@Test void shouldAutoApproveOnlyVerifiedInvoice()    // VERIFIED → AUTO_APPROVE; UNVERIFIED, MISSING → REVIEW
@Test void shouldStillRejectWhenAiRejectsUnverifiedInvoice()   // AI REJECT + MISSING → REJECT

// ProcessClaimSubmissionsServiceTest
@Test void shouldSendUnverifiedInvoiceToReviewEvenWhenAiApproves() {
    submittedHealthClaim(PolicyStatus.ACTIVE);
    ocr.state = () -> new OcrJobState.Succeeded(
            InvoiceIdentity.from("0319000233", "1C26TSM", "60862399", "UNAVAILABLE"));
    assertThat(service.processNext()).contains(Outcome.AWAITING_REVIEW);
    assertThat(stored().invoice().check()).isEqualTo(InvoiceCheck.UNVERIFIED);
    assertThat(store.claims).isEmpty();
}
@Test void shouldKeepInvoiceIdentityWhenAssessmentIsRetried()
    // AI sập lượt 1 → ASSESSING, invoice().check() == VERIFIED; đến hạn lại → AUTO_APPROVED, ocr.stateCalls == 1
@Test void shouldAskOcrOnceForAssessingSubmissionFromBeforeV7()
    // lưu sẵn hồ sơ ASSESSING, invoice == null; OCR Pending(5 s) → WAITING_FOR_OCR, vẫn ASSESSING, attempts không tăng;
    // đến hạn lại, OCR Succeeded → AUTO_APPROVED
```

- [ ] **Bước 2:** chạy `-Dtest='AssessmentTest,ProcessClaimSubmissionsServiceTest'` → lỗi biên dịch.
- [ ] **Bước 3: hiện thực domain và job**
  - `route`: `AUTO_APPROVE` đòi thêm `VERIFIED`; kết quả khác giữ nguyên.
  - `process()`: hỏi OCR khi `OCR_PENDING` **hoặc** `invoice() == null`. Dùng biến `current` khai báo ngoài `try`, gán `withInvoice(...)` khi OCR xong; `assess` và nhánh `catch` đều dùng `current`.
  - OCR `Pending` ở hồ sơ `ASSESSING`: dùng `retryAssessmentLater`, không dùng `waitForOcr`.
  - `FakeClaimServices.Ocr` mặc định trả hóa đơn `VERIFIED` ở bảng số liệu chung.
- [ ] **Bước 4:** chạy lại bước 2 → PASS.
- [ ] **Bước 5: test IT.** Sửa `ServiceStubs`: `result` có `extraction` (thêm ba trường) và `verification`, đúng `contracts/openapi/ai-service.yaml`. Bản ba tham số gọi bản mới với `invoiceNo(jobId)` và `"VERIFIED"`; `invoiceNo` là 8 chữ số suy ra từ `jobId` để mỗi hồ sơ một hóa đơn. Đường dẫn trong `shouldProxyOcrResultAndAnswerGoneAfterPurge` đổi thành `$.result.extraction.invoice_type`.

```java
@ParameterizedTest @ValueSource(strings = {"NOT_FOUND", "UNAVAILABLE"})
void shouldNotAutoApproveInvoiceThatLookupDidNotVerify(String verification)
    // AI trả APPROVE, Fraud 0 → AWAITING_REVIEW; DB: invoice_check 'UNVERIFIED', invoice_fingerprint khác NULL; 0 claim
@Test void shouldTreatJsonNullInvoiceNumberAsMissing()
    // invoiceNo = null (JSON null) → AWAITING_REVIEW; invoice_check 'MISSING', invoice_fingerprint NULL
// shouldAutoApproveCleanSubmissionEndToEnd: thêm assert invoice_check 'VERIFIED'
// và invoice_fingerprint = InvoiceFingerprint.of(TAX_CODE, SYMBOL, invoiceNo(<ocr_job_id trong DB>))
```

- [ ] **Bước 6: hiện thực adapter.** V7 chứa câu `ALTER TABLE policy.claim_submission` của mục 4.2. Adapter JDBC đọc và ghi hai cột ở mọi câu `UPDATE`. `AiServiceClient.state` lấy chuỗi bằng `asText(null)`; `result` là `null` → `MISSING`.
- [ ] **Bước 7:** chạy `ClaimSubmissionIT` → PASS, gồm cả test có sẵn cho kết quả đã dọn.
- [ ] **Bước 8: commit** `feat(policy): auto-approve only claims with a verified invoice`.

### Task 3: một hóa đơn một claim được duyệt, ràng buộc ở DB

Lõi và API đi chung một task: `CHECK ck_claim_auto_has_invoice` làm kênh `AUTO` của API hỏng nếu bên gọi chưa gửi hóa đơn.

**Files:**

- Modify: `V7__claim_invoice_fingerprint.sql` (thêm phần `claim`); `P/domain/model/Claim.java`; `P/application/command/ApproveClaimCommand.java`; `P/application/port/in/ClaimRefusal.java`; `P/application/port/out/ClaimPersistencePort.java`; `P/application/service/{ClaimDecisionCore,SubmissionClaimKeys}.java`; `P/adapter/out/persistence/JdbcClaimPersistenceAdapter.java`; `P/adapter/in/web/{ApproveClaimRequest,ClaimController}.java`; `contracts/openapi/policy.yaml`
- Test: `ApproveClaimServiceTest`, `InMemoryPolicyStore`, `ClaimFixtures`, `ClaimTest`, `ClaimApprovedTest`, `PolicyKafkaIT`, `ClaimApprovalApiIT`

**Interfaces:**

- Consumes: Task 1; `ClaimSubmission.invoice()`.
- Produces:
  - `Claim.invoice()` và `ApproveClaimCommand.invoice()`: `InvoiceFingerprint`, có thể `null`, đứng ngay sau `assessmentId`.
  - `ClaimPersistencePort`: `boolean insert(Claim)` (false = hóa đơn đã có claim `APPROVED`), `Optional<Claim> findApprovedByInvoice(InvoiceFingerprint)`.
  - `ClaimRefusal.DUPLICATE_INVOICE(422)`.
  - Test: `InMemoryPolicyStore.beforeClaimInsert` (`Runnable`), `ClaimFixtures.approvedOnOtherPolicy(InvoiceFingerprint)` (khác hợp đồng, `claimId` `CLM-2026-0000000BB66`, khác khóa).

- [ ] **Bước 1: test unit** trong `ApproveClaimServiceTest`. Helper `command(...)` lấy `claimId` làm số hóa đơn, nên mỗi claim một hóa đơn; thêm bản nhận `InvoiceFingerprint`.

```java
// shouldCutToRemainingLimitAndWriteEverythingInOneTransaction: thứ tự ghi mới
.containsExactly("1:claim CLM-2026-1302 APPROVED", "1:claim_limit used 100000000.00",
        "1:outbox ClaimApproved CLM-2026-1302");

@Test void shouldRefuseInvoiceAlreadyApprovedOnAnotherPolicy() {
    e2Policy();
    store.claims.add(ClaimFixtures.approvedOnOtherPolicy(INVOICE));
    ApproveClaimResult result = service.approve(command("CLM-2026-1302", "5000000", "key-dup-0001", HASH_A, INVOICE));
    assertThat(refusal(result)).isEqualTo(ClaimRefusal.DUPLICATE_INVOICE);
    assertThat(((Refused) result).detail()).contains("CLM-2026-0000000BB66").doesNotContain(INVOICE.value());
    assertThat(store.writes).isEmpty();
}
@Test void shouldLeaveLimitUntouchedWhenInsertLosesTheRace()
    // beforeClaimInsert thêm approvedOnOtherPolicy(INVOICE) → DUPLICATE_INVOICE; used vẫn 92.000.000; claimEvents rỗng
@Test void shouldReplayApprovedCommandInsteadOfReportingDuplicate()
    // gửi cùng lệnh hai lần → lần hai Decided, replayed = true
@Test void shouldNotReserveInvoiceWhenLimitIsExhausted()
    // hạn mức còn 0 → claim REJECTED; findApprovedByInvoice(INVOICE) rỗng
@Test void shouldRequireInvoiceOnAutoChannelOnly()
    // AUTO + null → IllegalArgumentException; MANUAL + null → tạo được
```

- [ ] **Bước 2:** chạy `-Dtest=ApproveClaimServiceTest` → lỗi biên dịch.
- [ ] **Bước 3: hiện thực lõi** theo thứ tự bảy bước ở mục 4.4.
  - `LimitCharge` tính từ `current.consume(...)` trước khi lưu; `limits.update` chỉ gọi khi `insert` trả `true`.
  - `insert` trả `false` thì đọc lại claim thắng bằng `findApprovedByInvoice` để lấy mã cho `detail`.
  - Luật "AUTO phải có hóa đơn" đặt ở `ApproveClaimCommand`, **không** đặt ở constructor `Claim`: claim tự duyệt trước V7 đọc lên không có dấu vân tay.
  - `SubmissionClaimKeys.approveCommand` lấy dấu vân tay từ hồ sơ, `null` khi hồ sơ không có. Chuỗi băm khóa ở đó giữ nguyên.
- [ ] **Bước 4:** chạy lại bước 2, rồi cả bộ unit → PASS.
- [ ] **Bước 5: test IT** trong `ClaimApprovalApiIT`. `body(...)` cũ sinh số hóa đơn mới mỗi lần gọi (test gửi lại phải dùng lại đúng chuỗi body); thêm bản nhận `invoiceNo`. `PolicyKafkaIT` thêm hóa đơn vào lệnh `AUTO`.

```java
@Test @DisplayName("50 luồng, 50 claim, một hóa đơn trên hai hợp đồng → đúng một claim được duyệt, một ClaimApproved")
void shouldApproveOneInvoiceOnceAcrossPolicies() throws Exception {
    UUID a = e2Policy();                       // mỗi hợp đồng đã dùng 92 triệu / 100 triệu
    UUID b = e2Policy();
    // luồng i: claimId() và key() riêng, body(i % 2 == 0 ? a : b, "INPATIENT", "5000000", "APPROVE", 0, invoiceNo)
    assertThat(statuses).filteredOn(s -> s == 201).hasSize(1);
    assertThat(statuses).filteredOn(s -> s == 422).hasSize(49);     // code đều là DUPLICATE_INVOICE
    assertThat(claimApprovedEvents(a) + claimApprovedEvents(b)).isEqualTo(1);
    // hợp đồng thắng: đã dùng 97.000.000; hợp đồng thua: vẫn 92.000.000; tổng đúng một dòng policy.claim
}
@Test void shouldKeepInvoiceUsableAfterLimitExhaustedRejection()   // hợp đồng hết hạn mức → 201 REJECTED; cùng hóa đơn ở hợp đồng khác → 201 APPROVED
@Test void shouldRequireInvoiceIdentity()                          // thiếu "invoice" → 400; "number": "---" → 400, code INVALID_INVOICE; không có claim nào
@Test void shouldRejectAutoApprovedClaimWithoutFingerprintAtDatabaseLevel()
    // UPDATE policy.claim SET invoice_fingerprint = NULL trên claim system:auto → DataIntegrityViolationException
```

- [ ] **Bước 6: hiện thực** phần còn lại của V7 và adapter: `INSERT ... ON CONFLICT (invoice_fingerprint) WHERE status = 'APPROVED' DO NOTHING`, trả `update == 1`. API nhận `InvoiceDto(@NotBlank @Size(max = 20) sellerTaxCode, symbol, number)`; dấu vân tay nối vào cuối `requestHash`.
- [ ] **Bước 7:** chạy `-Dit.test='ClaimApprovalApiIT,PolicyKafkaIT,ClaimSubmissionIT'` → PASS.
- [ ] **Bước 8: OpenAPI.** `ApproveClaimRequest.invoice` bắt buộc, mã 422 `DUPLICATE_INVOICE`. Kiểm: `npx --yes @redocly/cli@1.25.0 lint contracts/openapi/policy.yaml` → không lỗi.
- [ ] **Bước 9: commit** `feat(policy)!: allow one approved claim per invoice`, có `BREAKING CHANGE:` về trường `invoice` của `/approval`.

### Task 4: báo trùng cho AI, người duyệt và API tra cứu

**Files:**

- Modify: `P/application/port/out/ClaimAssessmentPort.java`; `P/application/service/{ProcessClaimSubmissionsService,ClaimSubmissionQueryService}.java`; `P/application/port/in/GetClaimSubmissionQuery.java`; `P/adapter/out/ai/AiServiceClient.java`; `P/adapter/in/web/{ClaimSubmissionResponse,ClaimSubmissionController}.java`; `P/config/ClaimSubmissionConfig.java`; `contracts/openapi/policy.yaml`
- Create: `T/application/service/ClaimSubmissionQueryServiceTest.java`
- Test: `ProcessClaimSubmissionsServiceTest`, `ReviewClaimServiceTest`, `ClaimSubmissionIT`

**Interfaces:**

- Consumes: `findApprovedByInvoice`, `ClaimFixtures.approvedOnOtherPolicy`, `ServiceStubs.ocrJobJson` năm tham số.
- Produces:
  - `AssessRequest` thêm trường cuối `String duplicateOfClaimId` (có thể `null`); constructor của `ProcessClaimSubmissionsService` nhận `ClaimPersistencePort claims` ngay sau `limits`.
  - `View(ClaimSubmission submission, Claim claim, String duplicateOfClaimId)`.
  - JSON của `GET /v1/claims/{id}`: `"invoice": {"check": "...", "duplicateOfClaimId": "..." | null}`, hoặc `null` khi chưa OCR xong.

- [ ] **Bước 1: test unit**

```java
// ProcessClaimSubmissionsServiceTest
@Test void shouldKeepAssessKeyUnchangedUnlessInvoiceIsDuplicate() {
    // request mẫu: CLM-2026-0000000AA55, SK-2026.1, ocrJobId 0193a9e2-0000-7000-8000-000000000a55,
    // effectiveAt 2026-09-20T00:00+07:00, inpatientUsed 12.000.000 VND, incident null, BehaviorFeatures(400, 3, false)
    assertThat(assessKey(sample(null))).isEqualTo("claim:CLM-2026-0000000AA55:assess:0191292e9ec2f893");
    assertThat(assessKey(sample("CLM-2026-0000000BB66"))).isEqualTo("claim:CLM-2026-0000000AA55:assess:ba1ae56d1951b660");
}
@ParameterizedTest @ValueSource(strings = {"VERIFIED", "NOT_FOUND"})
void shouldTellAiWhichClaimAlreadyUsedTheInvoice(String verification)
    // store.claims có approvedOnOtherPolicy → assessor.requests.getFirst().duplicateOfClaimId() == "CLM-2026-0000000BB66"
@Test void shouldLeaveSubmissionToReviewerWhenInvoiceIsTakenDuringAssessment()
    // AI trả APPROVE nhưng trong lúc đó store.claims có thêm claim thắng → AWAITING_REVIEW, báo cáo vẫn được lưu,
    // số đã dùng trong hạn mức bằng 0, store.claimEvents rỗng

// ReviewClaimServiceTest
@Test void shouldRefuseDuplicateInvoiceThenAllowReject()
    // APPROVE → PolicyRefused(DUPLICATE_INVOICE), hồ sơ vẫn AWAITING_REVIEW; REJECT với khóa mới → REJECTED

// ClaimSubmissionQueryServiceTest
@Test void shouldNotReportWinnerAsDuplicateOfItself()    // hồ sơ APPROVED giữ hóa đơn → duplicateOfClaimId null
@Test void shouldReportWinnerOnLosingSubmission()        // hồ sơ khác cùng dấu vân tay → mã của claim thắng
@Test void shouldReportNothingBeforeOcrOrWithoutFingerprint()   // invoice null, và MISSING → duplicateOfClaimId null
```

- [ ] **Bước 2:** chạy ba class test trên → lỗi biên dịch.
- [ ] **Bước 3: hiện thực.** `assess()` tra claim trùng ngoài transaction, trước khi dựng `AssessRequest`. `assessKey` nối `"|dup:" + duplicateOfClaimId` vào cuối chuỗi băm, chỉ khi khác `null`. `assessBody()` ghi `history.duplicateOfClaimId` chỉ khi khác `null`.
- [ ] **Bước 4:** chạy lại bước 2 → PASS.
- [ ] **Bước 5: test IT** trong `ClaimSubmissionIT`. `sameInvoice(String invoiceNo)` gán `STUBS.ocrJob` để mọi job trả cùng một hóa đơn `VERIFIED`.

```java
@Test @DisplayName("Nộp lại hóa đơn đã duyệt: AI nhận mã claim cũ, người duyệt bị 422, chỉ từ chối được")
void shouldBlockApprovalOfResubmittedInvoiceAndAllowReject()
    // hồ sơ 1 → AUTO_APPROVED; heldForReview(50); hồ sơ 2 ở hợp đồng khác → AWAITING_REVIEW
    // body assess thứ hai: /history/duplicateOfClaimId = claimId 1; body thứ nhất không có trường này
    // GET hồ sơ 2: invoice.check VERIFIED, invoice.duplicateOfClaimId = claimId 1; GET hồ sơ 1: duplicateOfClaimId null
    // review APPROVE 1.000.000 → 422 DUPLICATE_INVOICE, detail chứa claimId 1; REJECT → 200 REJECTED
    // hợp đồng 2: 0 ClaimApproved
@Test @DisplayName("Hai hồ sơ cùng hóa đơn được thẩm định song song → một hồ sơ được chi, hồ sơ kia chờ người duyệt")
void shouldPayOnceWhenBothSubmissionsPassAssessmentTogether()
    // hai hợp đồng, mỗi bên insertInpatientUsage 1.000.000; STUBS.duringAssess = CyclicBarrier(2).await(10 s)
    // hai luồng job.processNext() → containsExactlyInAnyOrder(AUTO_APPROVED, AWAITING_REVIEW)
    // tổng ClaimApproved = 1; hạn mức bên thua vẫn 1.000.000; GET bên thua có duplicateOfClaimId = bên thắng
```

- [ ] **Bước 6:** chạy `ClaimSubmissionIT` → PASS. `AWAITING_REVIEW` ở test song song phải đến từ lõi (log WARN `DUPLICATE_INVOICE`), không phải vì AI đã biết trùng.
- [ ] **Bước 7: OpenAPI.** `ClaimSubmission.invoice` và 422 `DUPLICATE_INVOICE` ở `/review`. Lint như Task 3.
- [ ] **Bước 8: commit** `feat(policy): report the claim that already used an invoice`.

### Task 5: trang web cho người duyệt

**Files:** Modify `W/index.html`, `W/app.js`.

**Interfaces:** Consumes `claim.invoice` của Task 4. Chỉ gán chữ bằng `textContent`.

- [ ] **Bước 1: thẻ OCR.** Thêm `<div id="invoice-check">` phía trên `#ocr`, vẽ trong `render(claim)` bằng `renderInvoice(claim)`. Không vẽ trong `loadOcr`: hàm đó chỉ chạy một lần, còn `duplicateOfClaimId` đổi giữa các lượt hỏi. `openClaim` xóa nội dung cũ.

| `invoice` | Chữ hiện |
| --- | --- |
| `null` | (trống) |
| `VERIFIED` | Hóa đơn điện tử: tra cứu khớp |
| `UNVERIFIED` | Hóa đơn điện tử: chưa xác minh được, hãy đối chiếu với ảnh |
| `MISSING` | Không đọc được định danh hóa đơn, hệ thống không kiểm được trùng |

- [ ] **Bước 2: thẻ người duyệt.** Có `duplicateOfClaimId`: `#review-cap` hiện "Hóa đơn đã được duyệt ở hồ sơ ‹mã›, chỉ được từ chối (SK-6.2)", mã là nút gọi `openClaim`. Nút Duyệt khóa khi SIU **hoặc** trùng. Khối `finally` của `review()` đang mở lại nút vô điều kiện; đổi thành đặt theo điều kiện khóa đó.
- [ ] **Bước 3: kiểm.** `node --check services/api-gateway/src/main/resources/static/app.js` → không lỗi. Repo không có test cho trang này, nên dựng server giả trong thư mục tạm (không commit) trả JSON mẫu cho năm hồ sơ: ba mức kiểm tra, trùng, và SIU. Mở bằng trình duyệt, chụp màn hình trường hợp trùng, bấm mã hồ sơ thấy mở đúng.
- [ ] **Bước 4: commit** `feat(gateway): show invoice check and block approval of duplicates`.

### Task 6: end-to-end

**Files:** Modify `E/E2eAiStub.java`, `E/ClaimSubmissionEndToEndIT.java`, `E/ClaimPayoutEndToEndIT.java`, `tests/e2e/README.md`.

**Interfaces, Produces:** `syntheticInvoice(String caseId)` sinh số hóa đơn mới; `syntheticInvoice(String caseId, String invoiceNo)` dùng số cho trước. Mỗi lần gọi ra byte khác nhau nhờ tEXt `scan_id` ngẫu nhiên.

- [ ] **Bước 1: sửa stub cho đúng hợp đồng.** `Job` thêm `invoiceNo` đọc từ tEXt `invoice_no`. `ocrJob` trả `result.extraction` + `result.verification` (`VERIFIED`). `report()` khi `history.duplicateOfClaimId` có giá trị: `MANUAL_REVIEW`, `approvedAmount` null, `coveredAmount` 21.838.000, đúng một tín hiệu `DUP_INVOICE` 50, trích `SK-6.2`. `approvalBody` thêm `invoice` với số mới mỗi lần gọi.
- [ ] **Bước 2: test**

```java
@Test @DisplayName("Hóa đơn H1 đã chi, nộp lại bằng ảnh khác → chờ duyệt → duyệt bị 422 → ngân hàng ghi có đúng một lần")
void shouldBlockResubmittedInvoiceAfterPayoutAndCreditOnce()
    // lần 1 → APPROVED, disbursement SUCCEEDED; lần 2 qua pod khác → AWAITING_REVIEW, fraudScore 50, invoice.duplicateOfClaimId = lần 1
    // review APPROVE "21838000" → 422 DUPLICATE_INVOICE
    // disbursementStatuses = ["SUCCEEDED"]; assertCreditedExactly(accountRef, 1, đầu kỳ + 21.838.000); hạn mức đã dùng 21.838.000
@Test @DisplayName("Hai hợp đồng nộp cùng một hóa đơn qua hai pod → đúng một lần ghi có")
void shouldPayOneInvoiceOnceAcrossTwoPoliciesAndPods()
    // nộp cùng lúc: hợp đồng A qua pod 0, B qua pod 1; chờ một bên APPROVED, một bên AWAITING_REVIEW
    // bên thắng: assertCreditedExactly(…, 1, …); bên thua: assertCreditedExactly(…, 0, số dư đầu kỳ), 0 dòng policy.claim
```

- [ ] **Bước 3:** đóng gói Payment và Policy song song (`mvn -B -f services/<tên>/pom.xml package -DskipTests`), rồi `mvn -B -f tests/e2e/pom.xml verify` → PASS toàn bộ, gồm các kịch bản cũ.
- [ ] **Bước 4:** thêm hai dòng vào bảng kịch bản của `tests/e2e/README.md`. **Commit** `test(e2e): prove one payout per invoice across policies and pods`.

### Task 7: tài liệu, kiểm tra toàn bộ

- [ ] **Bước 1: ADR.** Tạo `docs/adr/0017-one-payout-per-invoice.md` theo `0000-template.md`: `Accepted`, 2026-12-22. Nội dung từ mục 1, 3, 4.4, 7, 10. Thêm dòng 0017 vào `docs/adr/README.md` và bảng "Key decisions" của `README.md` gốc.
- [ ] **Bước 2: tài liệu kỹ thuật.**
  - `docs/database-schema.md`: V7, các cột mới, unique index, hai `CHECK`, điểm chờ mới trong thứ tự khóa.
  - `services/policy-service/CLAUDE.md`: mục mới về hóa đơn, thứ tự trong lõi, điểm chờ ở index, test mới. `services/policy-service/README.md`: thêm một dòng vào bảng Features.
  - "Migration tiếp theo" thành **V8** ở `CLAUDE.md` gốc, `services/policy-service/{CLAUDE,README}.md`. Tìm sót bằng `grep -rn "V7" --include=*.md . | grep -v docs/plans`.
- [ ] **Bước 3: tài liệu demo.**
  - `docs/claim-mock-data.md`: H3 chạy thật được 50, không phải 70 (chưa gửi `imagePhashSimilarity`).
  - `docs/evals/2026-12-claim-demo-week10.md`: ghi "đã sửa, ADR-0017" ở điểm 8, giữ nguyên quan sát cũ.
  - `README.md`: bỏ câu "Do not submit again a case that gets paid…" vì nó sai ngay khi PR này lên; ghi rõ thiếu `EINVOICE_REGISTRY_PATH` thì không hồ sơ nào tự duyệt; dòng E2 ghi rằng hai hồ sơ cùng ảnh nay bị chặn vì trùng hóa đơn. Phần demo mới để PR 2.
- [ ] **Bước 4: kiểm tra toàn bộ**, ba lệnh song song: `verify` của `policy-service`, `verify` của `api-gateway`, lint `contracts/openapi/*.yaml`. Xong thì chạy lại e2e nếu code Java đổi sau Task 6.
- [ ] **Bước 5: commit** `docs: record one payout per invoice (ADR-0017)`. Báo kết quả, soạn mô tả PR (có ghi chú phỏng vấn ở mục 10), **hỏi Thien trước khi push và mở PR**.

---

## PR 2: `chore/demo-second-e2-invoice` (sau khi PR 1 đã merge)

### Task 8: bộ ảnh demo có hóa đơn E2 thứ hai

**Files:** Modify `services/ai-intelligent-service/evals/datagen/{golden,build,__main__}.py`; Test `tests/unit/datagen/test_build.py`, `tests/unit/ocr_eval/test_expectations.py`.

**Interfaces, Produces:** `DatasetSet.DEMO = "demo"`; `golden.DEMO_ORDER = ("H1", "H4", "H5", "M4", "E3", "E2", "E2B")`; `golden.build_demo_specs() -> list[InvoiceSpec]`. Ảnh ra ở `…/demo/png/golden-<ca>.png`.

- [ ] **Bước 1: test**

```python
def test_demo_build_has_demo_cases_and_second_e2_invoice(tmp_path: Path) -> None:
    result = build(DatasetSet.DEMO, out=tmp_path, render=False)
    assert [row["case_id"] for row in _manifest(result.directory)] == ["H1", "H4", "H5", "M4", "E3", "E2", "E2B"]
    registry = json.loads((result.directory / "einvoice_registry.json").read_text(encoding="utf-8"))
    assert len(registry["entries"]) == 7

def test_e2b_is_another_clean_invoice_of_the_same_hospital() -> None:
    specs = {s.labels.case_id: s.invoice for s in golden.build_demo_specs()}
    assert specs["E2B"].total_amount == Decimal(9_000_000)   # lớn hơn 8 triệu còn lại: ai được duyệt trước cũng dùng hết hạn mức
    assert specs["E2B"].seller_tax_code == specs["E2"].seller_tax_code == "0319000273"
    assert specs["E2B"].invoice_no != specs["E2"].invoice_no
    assert validate(specs["E2B"]) == ()
# test_expectations.py: thêm DatasetSet.DEMO vào parametrize
```

- [ ] **Bước 2:** `cd services/ai-intelligent-service && uv run --system-certs --group datagen pytest tests/unit/datagen tests/unit/ocr_eval -q` → FAIL. (Máy này cần `--system-certs`, nếu không `uv` báo lỗi TLS.)
- [ ] **Bước 3: hiện thực `_e2b()`** theo khuôn `_e2()`, ảnh `CLEAN`. Các dòng dưới đã thử với `check_spec` và sổ hóa đơn: không lỗi.

| Trường | Giá trị |
| --- | --- |
| Đợt điều trị, ngày lập | 10/11/2026 đến 14/11/2026, lập 14/11/2026 |
| Chẩn đoán | A09 Viêm dạ dày ruột nhiễm khuẩn, điều trị tiếp |
| `MED-ROOM-STD` Giường bệnh thường | 4 ngày × 1.500.000 |
| `MED-IV` Dịch truyền Natri clorid 0,9% | 10 chai × 120.000 |
| `MED-BLOOD` Xét nghiệm công thức máu | 5 lần × 180.000 |
| `MED-CEF-1G` Ceftriaxone 1g | 20 lọ × 45.000 |

  `CASE_ORDER`, `build_golden_specs` và `mock-data/claims/invoices/` không đổi.
- [ ] **Bước 4:** chạy lại bước 2 → PASS. Chạy `uv run --system-certs ruff check .`, `mypy src evals`, `pytest`; `git diff --exit-code mock-data/claims/invoices` → không khác biệt. Render thật một lần: `python -m evals.datagen build --set demo` → 7 PNG.
- [ ] **Bước 5: commit** `chore(ai): add demo dataset with a second E2 invoice`.

### Task 9: ô chọn hai ảnh và runbook

**Files:** Modify `W/index.html`, `W/app.js`, `README.md`, `mock-data/README.md`, `services/ai-intelligent-service/README.md`, `docs/claim-mock-data.md`.

- [ ] **Bước 1: trang web.** `#image` thêm `multiple`. `submitOne(file)` nhận ảnh từ bên gọi. `GOLDEN_PNG_DIR` trỏ tới `…/gen1-seed20261115/demo/png/`. Gợi ý ảnh của E2 nêu cả `golden-E2.png` và `golden-E2B.png`.

| Số ảnh | Nộp hồ sơ | Nộp đồng thời 2 hồ sơ |
| --- | --- | --- |
| 0 | "Chọn ảnh hóa đơn" | "Chọn ảnh hóa đơn" |
| 1 | Nộp | Hai hồ sơ dùng chung ảnh (demo trùng hóa đơn) |
| 2 | "Nộp một hồ sơ thì chỉ chọn một ảnh" | Mỗi hồ sơ một ảnh (demo hạn mức) |
| Từ 3 | "Chọn tối đa hai ảnh" | "Chọn tối đa hai ảnh" |

  Giới hạn 5 MB kiểm từng ảnh.
- [ ] **Bước 2: kiểm** như Task 5 bước 3: `node --check`, rồi thử đủ tám ô của bảng, xem request gửi đi có đúng ảnh.
- [ ] **Bước 3: runbook (tiếng Anh).** Lệnh build và `EINVOICE_REGISTRY_PATH` chuyển sang bộ `demo`. Dòng E2: chọn hai ảnh. Thêm dòng "nộp lại H1": `DUP_INVOICE` 50, nút Duyệt bị khóa, không có lệnh chi thứ hai; ảnh đã đọc nên chỉ chạy bước thẩm định. Sửa bước 6 của kịch bản trong `docs/claim-mock-data.md`. Các lệnh đo OCR giữ bộ `golden`.
- [ ] **Bước 4:** `verify` của `api-gateway` → PASS. **Commit** `chore(demo): submit two E2 invoices and show duplicate blocking`. Báo kết quả, **hỏi Thien trước khi push và mở PR**.
- [ ] **Bước 5: demo thật (cần Thien quyết định lúc chạy).** Chạy H1, nộp lại H1, rồi E2 hai ảnh với AI thật, ghi kết quả vào báo cáo demo. Trên CPU mỗi ảnh mới mất khoảng 10 phút OCR.
