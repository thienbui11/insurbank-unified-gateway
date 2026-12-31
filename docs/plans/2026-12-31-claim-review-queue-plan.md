# Kế hoạch triển khai: hàng chờ duyệt hồ sơ bồi thường

> **Cho agent thực thi:** BẮT BUỘC dùng sub-skill `superpowers:subagent-driven-development` hoặc `superpowers:executing-plans` để làm từng task. Các bước dùng checkbox (`- [ ]`).

**Mục tiêu:** người duyệt đăng nhập ở trình duyệt sạch là thấy hồ sơ đang chờ mình, quyết định xong thì sang hồ sơ kế tiếp mà không gõ mã nào.

**Kiến trúc:** Policy thêm một API chỉ đọc, `GET /v1/claims?status=AWAITING_REVIEW`, dựa trên một index một phần. Trang web thêm một màn hình; hàm thuần `queue-view.js` biến câu trả lời của API thành câu chữ và dùng chung luật với trang hồ sơ.

**Công nghệ:** Java 21, Spring Boot 3.5, `JdbcTemplate`, Flyway, Testcontainers; HTML/CSS/JavaScript thuần, `node --test`, Playwright có sẵn trong AI Service. Không thêm thư viện nào.

**Trạng thái:** Thien duyệt ngày 31/12/2026, làm native.

**Thiết kế (duyệt 31/12/2026):** [2026-12-31-claim-review-queue-design.md](2026-12-31-claim-review-queue-design.md).

**Chia hai PR:**

| PR | Nhánh | Nội dung | Tách từ |
| --- | --- | --- | --- |
| 1 | `feat/policy-claim-review-queue` | API, index, test end-to-end (Task 1 đến 3) | `main` hiện tại, làm được ngay |
| 2 | `feat/gateway-claim-review-queue` | Màn hình (Task 4 đến 7) | `main` sau khi PR 68 và PR 1 đã merge |

Lý do tách: API phải có trước trang lúc triển khai, và phần Policy không phải chờ PR 68.

## Ràng buộc chung

- Không đổi API đang có, không đổi Payment, AI Service, hợp đồng Avro, realm Keycloak.
- Chỉ `claims:approve` đọc được danh sách.
- Danh sách không có: báo cáo AI, câu chữ trên hóa đơn, thư gửi khách, mã hợp đồng, dấu vân tay hóa đơn, khóa idempotency.
- Tối đa 50 hồ sơ, cố định ở máy chủ.
- V9 chỉ thêm index. Migration V1 đến V8 không đổi.
- Trang: không `package.json`, không thư viện, không CDN; CSP giữ nguyên từng ký tự; dữ liệu từ server chỉ đi qua `textContent`.
- `#CLM-…`, `#nop` và khóa `localStorage` `insurbank.recentClaims` giữ nguyên.
- Comment, tên hiển thị của test, giao diện: tiếng Việt. README và commit message: tiếng Anh.
- Không in mật khẩu demo. `GEMINI_API_KEY` để rỗng. Không `down -v`. Không đụng project Compose nào ngoài `insurbank-demo-web`.
- Duyệt kế hoạch này là cho phép commit ở máy. **Push, mở PR và merge phải hỏi Thien riêng.**

## Trọng tâm review

1. **Báo cáo AI thiếu `fraud`, hoặc tín hiệu không có mã:** danh sách vẫn mở, hồ sơ đó vẫn có một dòng. Một báo cáo lạ không được che cả hàng chờ (Task 1, 4).
2. **Hai hồ sơ nộp cùng một thời điểm:** thứ tự không đổi giữa hai lần hỏi (Task 2).
3. **Đang đứng ở một dòng bằng bàn phím thì danh sách cập nhật:** vẫn đứng ở dòng đó (Task 5).
4. **Đã mở hồ sơ rồi câu trả lời cũ của danh sách mới về:** không được vẽ đè lên hồ sơ (Task 5).
5. **Người khác quyết định trước (409):** người duyệt vẫn có đường sang hồ sơ kế tiếp (Task 6).

## Điểm khác so với thiết kế

| Điểm | Lý do |
| --- | --- |
| Tra hóa đơn trùng bằng truy vấn con, không nối bảng | `claim` và `claim_submission` trùng gần hết tên cột; truy vấn con dùng lại được danh sách cột và hàm đọc dòng có sẵn. Đã thử trên PostgreSQL 16: chỉ tra cho 50 dòng trả về |
| Hai PR thay vì một | Bảng ở trên |
| `assessment` có thể là `null` | Reviewer PR 1 tìm ra: một báo cáo không đọc được làm cả hàng chờ trả 500. Task 4 hiện dòng đó là "Chưa có số", "Không đọc được báo cáo thẩm định" |
| Dòng ghi "Nhập viện ngày…", "Tai nạn xe ngày…" | Trang hồ sơ đang gọi như vậy. Phác thảo trong thiết kế dùng tên khác |
| Đổi màn hình thì tiêu điểm bàn phím về tiêu đề | Bấm một dòng thì dòng đó biến mất; không làm gì thì người dùng bàn phím quay lại đầu trang |
| Chữ "InsurBank" dẫn về trang đầu thay vì `#nop` | Trang đầu của người duyệt giờ là hàng chờ |

---

## PR 1: Policy

Đường dẫn ngắn trong PR này: `P/` = `services/policy-service/src/main/java/com/insurbank/policy/`, `T/` = `services/policy-service/src/test/java/com/insurbank/policy/`.

### Task 1: đọc mã tín hiệu gian lận từ báo cáo

**File:**
- Sửa: `P/domain/model/Assessment.java`, `P/adapter/out/ai/ClaimAssessmentJson.java`
- Sửa (chỉ thêm tham số constructor): `T/application/service/FakeClaimServices.java`, `T/domain/model/AssessmentTest.java`, `T/domain/model/ClaimSubmissionTest.java`
- Tạo: `T/adapter/out/ai/ClaimAssessmentJsonTest.java`

**Giao diện tạo ra:** `Assessment` thêm `List<String> signals` giữa `citedClauses` và `rawJson`, chép bằng `List.copyOf`. Mã giữ nguyên chuỗi, không thành enum: AI thêm tín hiệu mới thì Policy vẫn đọc được. `route` và `checkReviewApproval` không dùng tới nó.

- [x] **Bước 1:** viết test:

```java
@Test void shouldReadSignalCodesInReportOrder()
    // "fraud":{"score":45,"signals":[{"code":"BEHAVIOR_ANOMALY"},{"code":"NEW_SIGNAL"}]}
    assertThat(parsed.signals()).containsExactly("BEHAVIOR_ANOMALY", "NEW_SIGNAL");

@ParameterizedTest @DisplayName("Báo cáo không có tín hiệu đọc được: danh sách rỗng, không ném lỗi")
void shouldReadNoSignalsFromIncompleteReport(String fraud)
    // null | {"score":0} | {"score":0,"signals":null} | {"score":0,"signals":[{"weight":5}, "x"]}
    assertThat(parsed.signals()).isEmpty();
```

- [x] **Bước 2:** `mvn -B -o -f services/policy-service/pom.xml test -Dtest=ClaimAssessmentJsonTest`. Mong đợi: lỗi biên dịch, chưa có `signals()`.
- [x] **Bước 3:** hiện thực. Lấy `fraud.signals[].code`, chỉ nhận giá trị là chuỗi.
- [x] **Bước 4:** `mvn -B -o -f services/policy-service/pom.xml test`. Mong đợi: xanh toàn bộ, gồm `ArchitectureTest`.
- [x] **Bước 5:** commit `feat(policy): read fraud signal codes from the AI report`.

### Task 2: API danh sách

**File:**
- Tạo: `services/policy-service/src/main/resources/db/migration/V9__claim_review_queue_index.sql`, `P/domain/model/ReviewQueue.java`, `P/application/port/in/GetReviewQueueQuery.java`, `P/adapter/in/web/ReviewQueueResponse.java`, `T/adapter/in/web/ReviewQueueIT.java`
- Sửa: `P/application/port/out/ClaimSubmissionPersistencePort.java`, `P/application/service/ClaimSubmissionQueryService.java`, `P/adapter/out/persistence/JdbcClaimSubmissionPersistenceAdapter.java`, `P/adapter/in/web/ClaimSubmissionController.java`, `P/infrastructure/security/SecurityConfig.java`, `T/application/service/InMemoryPolicyStore.java`, `T/config/MigrateDatabaseIT.java` (hai chỗ `"8"` thành `"9"`), `contracts/openapi/policy.yaml`

**Giao diện dùng:** `Assessment.signals()` của Task 1.

**Giao diện tạo ra:**

```java
// domain.model
public record ReviewQueue(int total, int decidable, List<Waiting> items) {
    // kiểu riêng, không dùng ClaimSubmission: aggregate đòi hồ sơ chờ duyệt phải có báo cáo hợp lệ
    public record Waiting(String claimId, Benefit benefit, LocalDate eventDate, String submittedBy, Instant createdAt,
            BehaviorStatus behaviorStatus, InvoiceCheck invoiceCheck, String duplicateOfClaimId, Assessment assessment) {}
}
// application.port.in
ReviewQueue awaitingReview(String reviewer);                    // GetReviewQueueQuery
// application.port.out
ReviewQueue findAwaitingReview(String reviewer, int limit);     // ClaimSubmissionPersistencePort
// ClaimSubmissionQueryService hiện thực GetReviewQueueQuery
static final int REVIEW_QUEUE_LIMIT = 50;
```

JSON trả về: đúng mục 4 của thiết kế. `reviewer` là `sub` của JWT, lấy bằng `ClaimController.subject(jwt)`.

Câu SQL (ghép với hằng `COLUMNS` sẵn có, đọc dòng bằng hàm sẵn có):

```sql
SELECT <COLUMNS>,
       (SELECT c.claim_id FROM policy.claim c
        WHERE c.invoice_fingerprint = claim_submission.invoice_fingerprint
          AND c.status = 'APPROVED' AND c.claim_id <> claim_submission.claim_id) AS duplicate_of,
       count(*) OVER () AS total,
       count(*) FILTER (WHERE submitted_by <> ?) OVER () AS decidable
FROM policy.claim_submission
WHERE status = 'AWAITING_REVIEW'
ORDER BY (submitted_by = ?), created_at, id
LIMIT ?
```

Không có dòng nào thì hai số đếm là 0. Truy vấn con trả tối đa một dòng nhờ `uq_claim_approved_per_invoice`.

- [x] **Bước 1:** viết `ReviewQueueIT`, cùng cấu hình Spring với `ClaimApprovalApiIT` để dùng chung context. Chèn hồ sơ thẳng bằng SQL. Trước mỗi test, đóng hồ sơ `AWAITING_REVIEW` còn lại của test khác bằng `UPDATE` sang `REJECTED` (cách làm có trong `ClaimSubmissionIT.shouldRejectSelfReviewAtDatabaseLevel`), vì các IT dùng chung database.

```java
void shouldListOldestFirstAndOwnClaimsLast()
    // officer nộp 05:00 và 03:00, chính reviewer nộp 01:00
    assertThat(claimIds(queue)).containsExactly(older, newer, own);
    assertThat(queue.get("total").asInt()).isEqualTo(3);
    assertThat(queue.get("decidable").asInt()).isEqualTo(2);

void shouldKeepOrderOfClaimsSubmittedAtTheSameInstant()
    // ba hồ sơ cùng created_at, chèn ngược thứ tự id
    assertThat(claimIds(queue)).containsExactly(lowId, midId, highId);

void shouldListOnlyClaimsAwaitingReview()
    // mỗi trạng thái trong ClaimSubmissionStatus một hồ sơ
    assertThat(claimIds(queue)).containsExactly(awaiting);

void shouldReturnFiftyOldestAndCountAll()
    // 51 hồ sơ của officer, một của reviewer
    assertThat(queue.get("items")).hasSize(50);
    assertThat(claimIds(queue)).doesNotContain(newest, own);
    assertThat(queue.get("total").asInt()).isEqualTo(52);
    assertThat(queue.get("decidable").asInt()).isEqualTo(51);

void shouldNameTheClaimThatTookTheInvoiceAfterThisOneStartedWaiting()
    assertThat(queue().at("/items/0/invoice/duplicateOfClaimId").isNull()).isTrue();
    // chèn claim APPROVED cùng dấu vân tay
    assertThat(queue().at("/items/0/invoice/duplicateOfClaimId").asText()).isEqualTo(winner);

void shouldExposeOnlyTheAgreedFields()
    assertThat(names(item)).containsExactlyInAnyOrder("claimId", "status", "benefit", "eventDate", "submittedBy",
            "createdAt", "behaviorStatus", "invoice", "assessment");
    assertThat(names(item.get("invoice"))).containsExactlyInAnyOrder("check", "duplicateOfClaimId");
    assertThat(names(item.get("assessment"))).containsExactlyInAnyOrder("decision", "claimedAmount", "coveredAmount",
            "approvedAmount", "fraudScore", "citedClauses", "signals");

void shouldAnswerEmptyQueue()                     // 200, total 0, decidable 0, items []

@ParameterizedTest void shouldRefuseCallersWithoutApproveScope(HttpMethod method)   // GET, HEAD
    // claims:submit → 403; claims:approve:auto → 403; không token → 401

void shouldRejectMissingOrOtherStatus()
    // không có status → 400 MISSING_REQUIRED_INPUT; APPROVED và chuỗi rỗng → 400 INVALID_STATUS
```

- [x] **Bước 2:** `mvn -B -o -f services/policy-service/pom.xml verify -Dtest=ArchitectureTest -Dit.test=ReviewQueueIT,MigrateDatabaseIT`. Mong đợi: đỏ, `GET /v1/claims` trả 405 và version cao nhất vẫn là 8.
- [x] **Bước 3:** thêm V9 (nguyên văn ở mục 6 của thiết kế), port, adapter, service, controller. **Chưa** sửa `SecurityConfig`. Chạy lại. Mong đợi: chỉ còn `shouldRefuseCallersWithoutApproveScope` đỏ, vì `claims:submit` và `claims:approve:auto` nhận 200. Đó là bằng chứng của bẫy ở mục 5 của thiết kế.
- [x] **Bước 4:** thêm luật `HttpMethod.GET, "/v1/claims"`. Mong đợi: `GET` xanh, `HEAD` vẫn đỏ. Bỏ `HttpMethod.GET` khỏi luật và đặt nó sau luật `POST /v1/claims`. Mong đợi: xanh hết.
- [x] **Bước 5:** `contracts/openapi/policy.yaml`: thêm `get` (`operationId: listClaimsAwaitingReview`) với tham số `status` bắt buộc, `enum: [AWAITING_REVIEW]`; schema `ReviewQueue` và `ReviewQueueItem` ghi đủ `required`; các mã 400, 401, 403. Kiểm file đọc được bằng PyYAML ở máy; `redocly lint` chạy trên CI.
- [x] **Bước 6:** `mvn -B -o -f services/policy-service/pom.xml verify -DargLine="-Xmx384m"`. Mong đợi: xanh toàn bộ.
- [x] **Bước 7:** commit `feat(policy): list claims awaiting review, oldest first`.

### Task 3: end-to-end, tài liệu, rà soát

**File:**
- Sửa: `tests/e2e/src/test/java/com/insurbank/e2e/ClaimSubmissionEndToEndIT.java`, `services/policy-service/README.md`, `services/policy-service/CLAUDE.md`, `docs/database-schema.md`, `CLAUDE.md`

- [x] **Bước 1:** trong ca H5 (`shouldRouteBehaviourAnomalyToReviewerAndPayOnceAfterApproval`), sau khi hồ sơ tới `AWAITING_REVIEW`, hỏi danh sách ở `policyUrl(1)` bằng token người duyệt, lấy đúng dòng có `submittedBy` là người nộp và `createdAt` mới nhất, rồi dùng **mã trong dòng đó** cho các bước duyệt phía sau:

```java
assertThat(waiting.path("claimId").asText()).isEqualTo(claimId);
assertThat(waiting.at("/assessment/fraudScore").asInt()).isEqualTo(50);
assertThat(waiting.at("/assessment/approvedAmount").isNull()).isTrue();
// sau khi duyệt
assertThat(claimIdsInQueue()).doesNotContain(claimId);
```

- [x] **Bước 2:** `make e2e`. Mong đợi: xanh toàn bộ, số test không giảm.
- [x] **Bước 3:** tài liệu. README tiếng Anh: thêm dòng `GET /v1/claims?status=AWAITING_REVIEW`. `CLAUDE.md` của Policy: API, quyền, thứ tự và lý do luật không ghi phương thức. `docs/database-schema.md`: V9 và index. Migration tiếp theo của Policy thành **`V10`** ở cả ba nơi (`CLAUDE.md` gốc, `CLAUDE.md` của Policy, `docs/database-schema.md`).
- [x] **Bước 4:** commit `test(e2e): let the reviewer find the claim in the queue` và `docs(policy): describe the review queue`.
- [x] **Bước 5:** một reviewer độc lập đọc toàn nhánh theo mục "Trọng tâm review". Sửa lỗi Critical và Important, mỗi lỗi có test đỏ trước. Chạy lại `verify` và `make e2e` nếu có sửa code.
- [ ] **Bước 6:** hỏi Thien trước khi push và mở PR 1. PR 67 và PR 68 cũng sửa `CLAUDE.md` gốc hoặc tài liệu chung: nếu xung đột thì merge `main` vào nhánh, không rebase.

---

## PR 2: trang web

**Chỉ bắt đầu khi PR 68 và PR 1 đã vào `main`.** Đường dẫn ngắn: `S/` = `services/api-gateway/src/main/resources/static/`, `W/` = `services/api-gateway/src/test/web/`.

### Task 4: câu chữ của danh sách

**File:**
- Tạo: `S/queue-view.js`, `W/queue-view.test.mjs`
- Sửa: `S/claim-view.js`, `W/fixtures.mjs`, `W/preview.mjs`, `W/preview.test.mjs`

**Giao diện tạo ra:**

```js
// claim-view.js: chỉ đổi cách chia hàm, không đổi một câu nào trên trang hồ sơ
export function reviewOf(claim, { canApprove, me })      // đã có, thêm export
export function reviewCause(claim)                       // "Hóa đơn có câu ra lệnh cho AI"; whyReview = câu này + phần đuôi
export function occasion(claim)                          // "khám ngoại trú ngày 12/11/2026"; subjectOf dùng lại
// mã tín hiệu lấy từ assessment.signals nếu có, không thì từ assessment.report.fraud.signals

// queue-view.js
export function screenOf(target, canApprove)             // → { screen: 'queue' | 'submit' | 'claim', id, notice }
export function queueView({ queue, me, now })            // → { headline, note, count, more, rows, own }
//   rows, own: [{ id, amount, amountNote, reason, detail, createdAt, tone: 'wait' | 'stop' }]
//   note: dòng phụ dưới tiêu đề, đổi theo now; more: "Đang hiện 50 hồ sơ nộp sớm nhất." hoặc null
export function ago(iso, now)                            // "2 giờ 14 phút trước"
export function nextView({ queue, me, current })         // → { text, id }; id null khi hết

// fixtures.mjs
export function queueItem(claim)                         // rút gọn GET /v1/claims/{id} thành một dòng danh sách
```

Câu chữ của từng loại dòng: bảng ở mục 7.2 của thiết kế. Các câu cố định:

| Lúc nào | Câu |
| --- | --- |
| Có hồ sơ | `3 hồ sơ chờ bạn duyệt`; dòng phụ `Hồ sơ lâu nhất nộp 2 giờ 14 phút trước.` |
| Không có | `Không có hồ sơ nào chờ bạn duyệt`; dòng phụ `Hồ sơ mới cần người duyệt sẽ tự hiện ở đây.` |
| Nhóm cuối | `Bạn nộp, chờ người khác duyệt` |
| Còn hồ sơ kế tiếp | `Còn 2 hồ sơ chờ bạn.` và link `Mở hồ sơ kế tiếp` |
| Hết | `Không còn hồ sơ nào chờ bạn duyệt.` |
| Người nộp mở `#duyet` | `Tài khoản của bạn không có quyền duyệt hồ sơ.` |

- [ ] **Bước 1:** viết test:

```js
test('trang nào mở theo địa chỉ và quyền', …)
// ['', true] → queue; ['', false] → submit; ['duyet', true] → queue; ['duyet', false] → submit kèm notice;
// ['nop', true] → submit; ['clm-2026-7b3c7bf41fdc', false] → claim, id viết hoa; ['abc', true] → submit kèm notice

test('danh sách và trang hồ sơ nói cùng một điều về mọi hồ sơ mẫu đang chờ', …)
// với mỗi hồ sơ AWAITING_REVIEW trong all: row từ queueItem(claim), v = claimView(claim)
assert.equal(row.amount === 'Chỉ được từ chối', v.review.mode === 'rejectOnly', name);
if (v.review.suggested !== null) assert.equal(row.amount, vnd(v.review.suggested), name);
if (v.review.mode === 'approve') assert.ok(v.note.startsWith(row.reason), name);

test('hồ sơ của chính người xem nằm riêng và không tính vào số chờ mình', …)
test('hồ sơ thiếu số tiền, điểm, tín hiệu, hoặc assessment là null, vẫn có một dòng, không in undefined hay NaN', …)
test('thời gian: vừa xong, phút, giờ, ngày; đồng hồ máy chạy chậm thì không ra số âm', …)
// 0 và −5 phút → "vừa xong"; 48 phút; 2 giờ 14 phút; 25 giờ → "1 ngày trước"
test('hơn 50 hồ sơ thì nói rõ đang hiện bao nhiêu', …)
test('hồ sơ kế tiếp: bỏ hồ sơ vừa quyết định và hồ sơ tự nộp', …)
```

- [ ] **Bước 2:** `make web-test`. Mong đợi: đỏ vì chưa có `queue-view.js`.
- [ ] **Bước 3:** hiện thực. Các test cũ của `claim-view` phải xanh **mà không sửa**: đó là bằng chứng câu chữ trang hồ sơ không đổi.
- [ ] **Bước 4:** `preview.mjs` phục vụ `GET /api/policy/v1/claims?status=AWAITING_REVIEW` từ các hồ sơ trong bộ nhớ, cùng thứ tự và cùng giới hạn 50; `officer` nhận 403. Test ở `preview.test.mjs`: duyệt một hồ sơ thì nó rời danh sách.
- [ ] **Bước 5:** `make web-test` xanh. Commit `feat(gateway): word the review queue with the claim page's rules`.

### Task 5: màn "Chờ duyệt"

**File:** sửa `S/index.html`, `S/app.css`, `S/app.js`, `W/check_page.py`.

**Quyết định:**
- `index.html`: `#nav-queue` sau `#nav-submit` (ẩn khi không có quyền duyệt); `#queue-view` là một cột, gồm `ol#queue`, `h2#own-title`, `ol#own-queue`, `p#queue-more`. Chữ "InsurBank" trỏ `/#`.
- Mỗi dòng là một link duy nhất tới `#CLM-…`, ba cột: tiền, lý do, thời gian. Dưới 900px xếp dọc. Dùng màu, phông có sẵn; không thẻ bo góc, không bóng đổ.
- `QUEUE_EVERY_MS = 10_000`. `document.hidden` thì không hỏi; `visibilitychange` thì hỏi ngay qua `nudge`.
- Chỉ dựng lại danh sách khi nội dung đổi (`part`), **không tính thời gian chờ** là nội dung: ô thời gian và dòng phụ `#lead` được cập nhật tại chỗ. `#headline` có `aria-live`, nên chỉ ghi lại khi chữ của nó đổi; nếu không thì mỗi phút trình đọc màn hình đọc lại một lần.
- Dựng lại thì trả tiêu điểm về link cùng mã; mã đó đã rời danh sách thì về `#headline`.
- Đổi màn hình bằng `hashchange` thì tiêu điểm về `#headline`. Lần mở trang đầu tiên thì không.
- Số ở thanh điều hướng cập nhật mỗi khi có câu trả lời của danh sách, và một lần khi người duyệt mở màn khác.
- API lỗi: giữ danh sách đang hiện, ghi lỗi ở `#notice`, lượt sau thành công thì xóa lỗi.

- [ ] **Bước 1:** viết các phần kiểm trong `check_page.py`:

| Hàm | Phải thấy |
| --- | --- |
| `queue_screen` | Đăng nhập xong là ở hàng chờ; số ở thanh điều hướng, tiêu đề và số dòng khớp nhau; đủ 7 bề ngang của `WIDTHS`, tương phản, không giá trị rỗng; chụp ảnh ở 1360 và 390 |
| `queue_empty_and_full` | Danh sách rỗng; 73 hồ sơ thì có câu "Đang hiện 50 hồ sơ" |
| `queue_keeps_the_keyboard` | Đứng ở dòng 2, hồ sơ 1 biến mất: vẫn ở đúng hồ sơ đó. Hồ sơ đang đứng biến mất: về tiêu đề. Chỉ thời gian đổi: không phần tử nào bị thay |
| `queue_survives_an_outage` | API trả 503: các dòng còn nguyên và có thông báo; API sống lại: thông báo mất |
| `queue_rests_when_hidden` | Thẻ ẩn trong 12 giây không có yêu cầu nào; hiện lại thì hỏi trong 1 giây |
| `late_queue_is_dropped` | Danh sách trả lời chậm 1,5 giây, đã mở hồ sơ trước đó: hồ sơ không bị vẽ đè, `#queue-view` vẫn ẩn |
| `submitter_has_no_queue` | `officer` không thấy mục "Chờ duyệt"; mở `#duyet` thì ở trang nộp kèm thông báo; không có yêu cầu nào tới API danh sách |

  Dữ liệu rỗng, đầy, lỗi, chậm: dùng `page.route` của Playwright, không thêm nút gạt vào `preview.mjs`. `queue_rests_when_hidden` ghi đè `document.hidden` rồi phát sự kiện.

- [ ] **Bước 2:** chạy riêng bảy hàm. Mong đợi: đỏ cả bảy.
- [ ] **Bước 3:** hiện thực, chạy lại tới khi xanh. Sau đó phá thử hai chỗ để biết phép kiểm có tác dụng: bỏ dòng canh `mine !== turn` (`late_queue_is_dropped` phải đỏ), bỏ bước trả tiêu điểm (`queue_keeps_the_keyboard` phải đỏ).
- [ ] **Bước 4:** chạy toàn bộ `check_page.py`, chia hai nhóm song song, `waiting_is_cheap` riêng. Phần cũ nào mở trang không kèm địa chỉ mà cần trang nộp thì đổi thành `site.open("nop")`; không nới điều kiện kiểm nào. Xem ảnh chụp bằng mắt.
- [ ] **Bước 5:** `make web-test` xanh. Commit `feat(gateway): add the review queue screen`.

### Task 6: sang hồ sơ kế tiếp

**File:** sửa `S/app.js`, `S/app.css`, `W/check_page.py`.

**Quyết định:** sau khi gửi quyết định và nhận `2xx` hoặc `409`, trang hỏi danh sách, đưa kết quả của `nextView` vào cuối cột quyết định (`p#next`) khi cột đó đã hiện kết quả. Hỏi danh sách lỗi thì bỏ qua, không báo lỗi: quyết định đã xong. `route()` xóa trạng thái này. Trang không tự chuyển.

- [ ] **Bước 1:** viết hai phần kiểm:

| Hàm | Phải thấy |
| --- | --- |
| `decide_two_in_a_row` | Chỉ dùng bàn phím: từ hàng chờ mở hồ sơ đầu, từ chối, tới "Mở hồ sơ kế tiếp", duyệt hồ sơ thứ hai. Số ở thanh điều hướng giảm 2. `/preview/requests` có đúng hai lệnh, hai khóa khác nhau, đúng hai mã hồ sơ |
| `someone_else_was_faster` | Đang mở hồ sơ thì người khác quyết định trước (giữ lại câu trả lời `GET` để trang chưa kịp biết); bấm từ chối nhận 409; trang hiện kết quả thật của hồ sơ và vẫn có đường sang hồ sơ kế tiếp |

- [ ] **Bước 2:** chạy, thấy đỏ. Hiện thực, chạy lại, xanh.
- [ ] **Bước 3:** `make web-test` và toàn bộ `check_page.py` xanh. Commit `feat(gateway): offer the next claim after a decision`.

### Task 7: chạy thật, tài liệu, rà soát

**Cần máy rảnh.** Hỏi Thien trước khi chạy. AI đọc một ảnh mới mất khoảng 10 phút trên máy này.

- [ ] **Bước 1:** khởi động lại project `insurbank-demo-web` với Policy bản mới (V9 chạy trên database có sẵn dữ liệu), Payment, AI Service, Gateway.
- [ ] **Bước 2:** `officer` nộp H5 (ảnh mới) và nộp lại E3 (ảnh đã đọc, hóa đơn đã chi ngày 31/12 nên phải ra "Chỉ được từ chối").
- [ ] **Bước 3:** `reviewer` đăng nhập ở trình duyệt sạch, không gõ mã: từ hàng chờ từ chối E3, sang H5, duyệt. Đối chiếu:
  - số tiền H5 ở trang, `policy.claim`, `payment.disbursement` và sổ cái ngân hàng giả lập bằng nhau, đúng một lệnh chi; E3 không có lệnh chi mới;
  - tên trường của một dòng API thật khớp với `queueItem()` trong `fixtures.mjs`;
  - `officer` gọi thẳng API danh sách nhận 403.
- [ ] **Bước 4:** dừng mọi thứ đã bật bằng `stop`, giữ volume, trả RAM của Ollama.
- [ ] **Bước 5:** tài liệu: `services/api-gateway/README.md` (tiếng Anh, thêm màn hàng chờ và ảnh chụp từ lượt chạy thật), `services/api-gateway/CLAUDE.md`, `docs/demo/README.md` (người duyệt tìm hồ sơ trong hàng chờ). Commit `docs(gateway): show the review queue`.
- [ ] **Bước 6:** `mvn -B -o -f services/api-gateway/pom.xml verify` và `make image-smoke SERVICE=api-gateway` xanh.
- [ ] **Bước 7:** một reviewer độc lập đọc toàn nhánh, cách làm như Task 3 bước 5.
- [ ] **Bước 8:** hỏi Thien trước khi push và mở PR 2.

## Đối chiếu với thiết kế

| Mục của thiết kế | Task |
| --- | --- |
| 4. API, 5. Quyền, 6. Database | 1, 2 |
| 7.1 Điều hướng, 7.2 Một dòng nói gì | 4, 5 |
| 7.3 Tự cập nhật | 5 |
| 7.4 Hồ sơ kế tiếp | 6 |
| 8. Điều có thể sai | 2 (thiếu quyền), 5 (Policy lỗi), 6 (409). Hai người cùng duyệt: test có sẵn ở `ClaimSubmissionIT` |
| 9. Kiểm chứng | 2, 3, 4, 5, 6, 7 |
| 10. Tài liệu | 2 (OpenAPI), 3, 7 |
