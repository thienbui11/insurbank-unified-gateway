# Policy Service: ghi chú cho Claude

Đọc kèm `CLAUDE.md` gốc. Thiết kế: ADR-0003, 0005, 0006, 0011, **0014** (thu lại, ân hạn, mất hiệu lực), **0017** (một hóa đơn một lần chi), **0022** (bốn mắt), `docs/database-schema.md`.

## Trạng thái

`policy.status`: `PENDING_ISSUE`, `ACTIVE`, `GRACE`, `LAPSED`, `CANCELLED`, `EXPIRED`.
`premium_schedule.status`: `SCHEDULED` → `COLLECTING` → `PAID`, hoặc `COLLECTING` → `OVERDUE` → (thu lại) `COLLECTING`. `CANCELLED` khi hợp đồng hủy.

- `ck_schedule_paid`: `PAID` khi và chỉ khi có `paid_at`.
- `uq_schedule_installment (policy_id, installment_no)`.
- Mỗi lần đổi trạng thái hợp đồng ghi `policy_status_history` (qua `PolicyTransition`, adapter không thể lưu trạng thái mà quên lịch sử). `@Version` trên `policy` và `premium_schedule`.
- **Kỳ nợ** = `OVERDUE`, hoặc `COLLECTING` với `collect_attempts > 1`. Định nghĩa nằm ở `PremiumSchedule.isInArrears()` và lặp lại trong SQL của `PremiumScheduleJpaRepository.findInArrears` và `PolicyJpaRepository.findGracePoliciesPastGrace`: sửa một chỗ phải sửa cả ba.

## Đã hiện thực (Tuần 4)

1. **`DuePremiumJob`** (`adapter.in.scheduler`) → `ScanDuePremiumsService`.
   - Mỗi lô một transaction: `claimDue` (`FOR UPDATE OF s SKIP LOCKED FOR SHARE OF p SKIP LOCKED`, chỉ hợp đồng `ACTIVE`/`GRACE`) → `COLLECTING`, `collect_attempts + 1` → outbox `PremiumDue`.
   - Lỗi quy tắc domain của một kỳ chỉ bỏ qua kỳ đó, không làm hỏng cả lô.
2. **`OutboxRelay`** (`infrastructure.outbox`): cùng khuôn Payment, JSON → Avro theo schema hợp đồng, header `event_id` + `correlation_id` (job không có request mở đầu nên correlation_id = eventId).
3. **`PaymentResultConsumer`** (`adapter.in.messaging`) → `RecordPaymentResultService`, một transaction cho mỗi sự kiện:
   1. inbox;
   2. **khóa dòng `policy`**;
   3. đối chiếu kỳ (hợp đồng, số kỳ, số tiền), lệch thì `InconsistentPaymentResultException` → DLT, inbox rollback;
   4. cập nhật kỳ và hợp đồng.
   - `PaymentSucceeded` → kỳ `PAID`; hợp đồng `GRACE → ACTIVE` nếu hết kỳ nợ. Kỳ đã `PAID` bởi payment khác thì không ghi đè (`DOUBLE_PAYMENT_DETECTED`). Kỳ `CANCELLED` giữ nguyên, chỉ ghi `last_payment_id`. Hợp đồng không còn hiệu lực: kỳ vẫn `PAID`, không tự khôi phục.
   - `PaymentFailed` cho kỳ `COLLECTING` → `OVERDUE` + `next_attempt_at` theo `GracePeriodRule` (hoặc `NULL` = chỉ thu tay). Hợp đồng `ACTIVE → GRACE`; kỳ nợ cũ nhất quá ân hạn thì `LAPSED`. Thu tay thất bại cho kỳ `OVERDUE`: giữ lịch thu lại.
   - Metric `policy.payment.results{event,outcome,attention}`, tạo sẵn mọi tổ hợp bằng 0; `attention="true"` (theo `needsAttention()`) làm bật cảnh báo `PaymentNeedsAttention`.
4. **`PolicyLapseJob`** (00:15 giờ Việt Nam) → `LapseOverduePoliciesService`: hợp đồng `GRACE` có kỳ nợ cũ nhất đã qua `due_date + grace_period_days` → `LAPSED`. Một transaction cho mỗi hợp đồng, khóa dòng `policy` như consumer.
5. **Kafka lỗi** (`KafkaConsumerConfig`, ADR-0011): retry vô hạn có backoff; `InvalidMessageException`, `InconsistentPaymentResultException`, lỗi deserialize → `<topic>.DLT`. Commit offset đầu tiên ngay khi được giao partition để lag luôn đo được (ADR-0018).

## Duyệt bồi thường (Tuần 9, PR 9a)

Thiết kế: [`docs/plans/2026-12-18-claim-payout-week9-design.md`](../../docs/plans/2026-12-18-claim-payout-week9-design.md).

- `POST /v1/claims/{claimId}/approval` (`ClaimController`) → `ApproveClaimService`, một transaction:
  1. tìm claim theo (`client_id`, `Idempotency-Key`) ngoài transaction (đường nhanh cho gửi lại);
  2. kiểm quyền theo Fraud Score (`ApprovalChannel`): `AUTO` < 30, `MANUAL` < 60. API này chỉ nhận tài khoản dịch vụ (`claims:approve:auto`, kênh `AUTO`), kênh `MANUAL` chỉ tới từ `/review` (ADR-0022);
  3. **khóa dòng `policy`**, tìm lại theo `claimId` và khóa idempotency;
  4. hợp đồng `ACTIVE`/`GRACE`, ngày sự kiện trong thời hạn, quyền lợi đúng nghiệp vụ, có cấu hình hạn mức; hóa đơn chưa được chi ở claim nào;
  5. `claim_limit` của năm hợp đồng chứa ngày sự kiện (mở lười), `approved = min(đề xuất, còn lại)`;
  6. INSERT `claim` (0 dòng = hóa đơn vừa bị claim khác chi, dừng ở đây), rồi mới UPDATE `claim_limit`, outbox `ClaimApproved` nếu `APPROVED`.
- Hết hạn mức: claim `REJECTED` (`LIMIT_EXHAUSTED`), trả 201, không có sự kiện. Từ chối vì quyền, hợp đồng, quyền lợi, trùng hóa đơn (`ClaimRefusal`): không ghi gì.
- Năm hợp đồng tính theo mốc kỷ niệm `effective_date` (`PolicyCoverage.policyYearOf`, xử lý 29/02).
- Tài khoản nhận tiền = `policy.debit_account_ref`; `approvedBy` = `system:auto` hoặc `sub` của JWT.
- `decidedAt` cắt về micro giây trước khi lưu để lần gửi lại trả đúng giá trị lần đầu.

Ngày nghiệp vụ (ân hạn, cron) theo `insurbank.premium-collection.business-zone` = Asia/Ho_Chi_Minh, không theo UTC.

## Hồ sơ nộp qua web (Tuần 10, PR 10a)

Thiết kế: [`docs/plans/2026-12-21-claim-submission-week10-design.md`](../../docs/plans/2026-12-21-claim-submission-week10-design.md), mục 5.

- Lõi quyết định tiền của 9a tách thành `ClaimDecisionCore` (chạy trong transaction của bên gọi). Ba đường dùng chung: API 9a (`ApproveClaimService`), job (kênh `AUTO`), người duyệt (kênh `MANUAL`). Dòng `claim` sinh từ hồ sơ có `client_id = policy:claim-submission`, `idempotency_key = submission:<id>` (`SubmissionClaimKeys`).
- `POST /v1/claims` (`ClaimSubmissionController` → `SubmitClaimService`): replay theo khóa → kiểm hợp đồng (`ClaimIntake`) → gửi ảnh sang AI **ngoài transaction** → `INSERT ... ON CONFLICT DO NOTHING`. AI sập: 503 + `Retry-After`, chưa ghi gì.
- `ClaimSubmissionJob` → `ProcessClaimSubmissionsService`, mọi pod:
  1. nhận hồ sơ bằng một câu UPDATE tự commit (`SKIP LOCKED` + `lease_token`/`lease_until`);
  2. ngoài transaction: hỏi job OCR (khi `OCR_PENDING`, hoặc hồ sơ trước V7 chưa có `invoice_check`), tra claim đã chi bằng hóa đơn này, lấy đặc trưng hành vi từ Payment (tối đa 3 lần, chờ 1 s, 2 s), `POST /v1/claims/assess`;
  3. TX ghi: `saveLeased` (`WHERE lease_token = ?`, mất hạn giữ thì bỏ kết quả) rồi định tuyến `Assessment.route`: tự duyệt bằng `ClaimDecisionCore` **cùng transaction**, `REJECT` của AI → `REJECTED`, còn lại `AWAITING_REVIEW`.
- Khóa idempotency của `assess` = `claim:<claimId>:assess:<16 hex SHA-256 đầu vào>`: cùng đầu vào thì AI trả bản đã lưu; đầu vào đổi (Payment lúc có lúc không, hạn mức đã dùng tăng, hóa đơn vừa được chi ở hồ sơ khác) thì thẩm định lại, không kẹt 422 `idempotency-key-reused`.
- Tự duyệt khi đồng thời: AI `APPROVE`/`PARTIAL`, Fraud Score < 30, số đề xuất dương, có điều khoản trích dẫn, `behavior_status = PROVIDED`, `invoice_check = VERIFIED`. Thiếu dữ liệu ngân hàng hay chưa xác minh được hóa đơn không bao giờ được coi là "sạch".
- **Bốn mắt (ADR-0022):** `sub` người duyệt trùng `submitted_by` → 403 `CLAIM_SELF_REVIEW`, cả duyệt lẫn từ chối. `ClaimSubmission.approve/reject` và V8 giữ cùng luật cho cả pod bản cũ: `ck_claim_submission_four_eyes`, và `ck_claim_manual_from_submission` (claim ghi tên người duyệt phải có `client_id` = `SubmissionClaimKeys.CLIENT_ID`, đổi hằng số này là phải đổi ràng buộc). Cả hai `NOT VALID`: migration bổ sung dữ liệu cho hồ sơ cũ phải bỏ qua dòng vi phạm. Không mở lại `/approval` cho người dùng: ở đó bên gọi tự khai số tiền và Fraud Score.
- Hàng chờ (`GET /v1/claims?status=AWAITING_REVIEW` → `ClaimSubmissionQueryService.awaitingReview`): một câu SQL trả cả danh sách (tối đa 50) lẫn `total`, `decidable`, nên chúng luôn khớp nhau; hồ sơ tự nộp xuống cuối. Chỉ `claims:approve`. Danh sách không trả báo cáo AI, mã hợp đồng, dấu vân tay hóa đơn (`ReviewQueueIT` so đúng tập trường); thêm trường thì sửa test và OpenAPI.
- Luật cho API đọc ở `SecurityConfig` **không ghi `HttpMethod.GET`** và đứng sau luật `POST` cùng đường dẫn: Spring trả lời `HEAD` bằng hàm xử lý `GET`, luật chỉ ghi `GET` thì `HEAD` lọt xuống `anyRequest()`; test 403 gọi cả hai phương thức (`ReviewQueueIT`, `ClaimSubmissionIT`).
- Người duyệt (`ReviewClaimService`): khóa `claim_submission` FOR UPDATE rồi mới gọi lõi; số tiền chỉ hạ, trần `coveredAmount`; SIU (≥ 60) không duyệt được; `AWAITING_REVIEW` mới duyệt được (409 nếu khác).
- Lỗi tạm thời (mạng, 5xx, 429, token, mạch mở) → `ExternalServiceUnavailableException` → backoff 10 s, 30 s, 2 phút, 10 phút; quá 8 lần `FAILED` (`AI_UNAVAILABLE`). AI 409 (OCR chưa xong) hẹn lại không tính lần; AI 400/422 → `FAILED` với mã của AI.
- Client HTTP (`adapter.out.ai.AiServiceClient`, `adapter.out.payment.PaymentBehaviorClient`, nối ở `ClaimSubmissionConfig`): token client-credentials của chính Policy (registration `policy-service`, principal cố định, cache), `BufferingClientHttpRequestFactory` vì AI đòi `Content-Length` cho multipart, timeout riêng (OCR 10 s, assess 120 s, Payment 5 s), circuit breaker Resilience4j riêng cho OCR (`ai-service-ocr`), thẩm định (`ai-service-assess`) và Payment. Cả ba lấy từ bean `CircuitBreakerRegistry` (`circuitBreakers`) để có số liệu `resilience4j.circuitbreaker.*`; breaker tạo ngoài registry thì cảnh báo `CircuitBreakerRejecting` không thấy. Không gộp hai breaker của AI: lúc nửa mở chỉ có 2 lượt gọi thử, một cuộc thẩm định giữ một lượt tới 120 s làm mọi lần nộp ảnh nhận 503. Không dùng `MultipartBodyBuilder` (cần Reactive Streams).
- Policy không lưu ảnh và JSON OCR; `GET /v1/claims/{id}/ocr` đọc thẳng từ AI (410 `OCR_RESULT_PURGED` khi đã dọn, 410 `OCR_RESULT_NOT_FOUND` khi AI trả 404). `assessment` (JSONB) là nguyên văn báo cáo AI để kiểm toán.
- `claimId` = `CLM-<năm>-<12 hex cuối của UUIDv7>`. Job đặt `correlation_id` = claimId vào MDC và header `X-Correlation-Id` khi gọi AI/Payment.

## Một hóa đơn một lần chi (ADR-0017)

Thiết kế: [`docs/plans/2026-12-22-duplicate-invoice-design.md`](../../docs/plans/2026-12-22-duplicate-invoice-design.md).

- **Chỗ chặn tiền là `uq_claim_approved_per_invoice`**, không phải AI và không phải khóa `policy` (hai hợp đồng là hai dòng khóa). `duplicateOfClaimId` gửi cho AI chỉ để báo cáo có `DUP_INVOICE` cho người duyệt đọc.
- `InvoiceFingerprint` = SHA-256 của bộ ba (mã số thuế, ký hiệu, số) sau chuẩn hóa. Đổi luật chuẩn hóa thì phải đổi tiền tố `v1` và điền ngược, nếu không hóa đơn cũ nộp lại sẽ lọt.
- Không ghi mã số thuế, ký hiệu, số hóa đơn hay giá trị băm ra log, thông báo lỗi hay API. Lỗi trùng chỉ nêu mã claim.
- `ClaimDecisionCore`: tìm replay **trước** kiểm trùng (nếu không, gửi lại lệnh đã thành công sẽ trùng với chính nó); INSERT **trước** trừ hạn mức (bên thua không có gì phải rollback).
- Câu `ON CONFLICT` của `JdbcClaimPersistenceAdapter` lặp lại điều kiện `WHERE` của index: sửa một chỗ phải sửa cả hai.
- `AWAITING_REVIEW` mà `invoice_check IS NULL` (thẩm định từ trước V7, hoặc ở pod bản cũ): duyệt được nhưng không có dấu vân tay, nên không được bảo vệ. Trang web cảnh báo.
- Không thêm cờ bỏ qua kiểm trùng.

## Thứ tự khóa (đừng đổi nếu chưa nghĩ kỹ)

- Consumer và job mất hiệu lực: khóa `policy` (chờ) → đọc/ghi `premium_schedule` (optimistic lock).
- Duyệt claim: khóa `policy` (chờ) → mở/đọc `claim_limit` → INSERT `claim` (có thể chờ ở index hóa đơn) → ghi `claim_limit` (version) → `outbox_event`. Bên đang giữ hóa đơn không chờ gì của bên kia nên không thành vòng.
- `DuePremiumJob`: khóa `premium_schedule` rồi `policy`, nhưng **cả hai đều SKIP LOCKED**, không bao giờ chờ, nên không deadlock dù ngược thứ tự.
- Hồ sơ nộp qua web (job và người duyệt): `claim_submission` (UPDATE có điều kiện hạn giữ, hoặc FOR UPDATE) → rồi lõi duyệt (như dòng trên). Cả hai đường cùng thứ tự nên không deadlock.
- Job và consumer cùng đổi một kỳ: bên commit sau bị optimistic lock từ chối, consumer giao lại và đọc trạng thái mới.

## Còn lại

- Phát hành hợp đồng, sinh lịch kỳ phí, API tra cứu (`contracts/openapi/policy.yaml`, gồm `remaining-limit`), job dọn outbox/inbox (giống `HousekeepingJob` của Payment).
- Tuần 10 đã xong 10a-10c: Keycloak, Gateway BFF và trang web ở 10b (`services/api-gateway/CLAUDE.md`), e2e hồ sơ H1/H5 ở 10c.
- Hoàn hạn mức khi chi tiền thất bại hẳn (ngoài phạm vi tuần 9).
- Câu hỏi mở Q3 (hoàn tiền) và Q4 (kỳ đầu của `PENDING_ISSUE`) trong `docs/architecture.md`.

## Giám sát (ADR-0018)

- `ClaimSubmissionMetrics`: gauge `policy.claim_submission.oldest.open.age` (giây), tính từ `created_at`; không có hồ sơ đang xử lý là 0, DB lỗi là `NaN` (cảnh báo `BusinessMetricUnreadable`). Mỗi gauge đọc DB có thể chờ tới 3 giây khi DB treo: thêm gauge thì `MonitoringContractIT` kiểm tổng thời gian so với `scrape_timeout`.
- `policy.claim_submission.processed{outcome}`: hồ sơ `FAILED` được đếm thành `FAILED_UNREADABLE` (chỉ `OCR_EXTRACTION_UNPARSEABLE`, ảnh hỏng) hoặc `FAILED_SYSTEM` (mọi mã khác, kể cả mã chưa biết), và `FAILED_SYSTEM` làm bật cảnh báo `ClaimSubmissionFailed`. Thêm chỗ dừng hẳn hồ sơ thì đi qua `ProcessClaimSubmissionsService.fail`.
- Counter dùng trong cảnh báo hay dashboard phải **tạo sẵn mọi tổ hợp nhãn bằng 0** khi khởi động (`PaymentResultConsumer`, `ClaimSubmissionJob`): chuỗi xuất hiện muộn thì `increase()` bỏ sót lần tăng đầu tiên.

## Không làm

- Không gọi Payment qua REST để thu phí (ADR-0003: choreography qua Kafka).
- Không quyết định câu hỏi mở **Q1** (MANUAL_API thu kỳ `COLLECTING`): giữ mặc định "không" cho tới khi Thien chốt.
- Không tự khôi phục hợp đồng `LAPSED` khi nhận được tiền: khôi phục là thủ tục riêng.

## Migration

V1-V9 trong `db/migration` là bất biến khi đã lên `main`. Migration tiếp theo: **V10**. Policy không có `db/migration-local`. Bảng `product_benefit_limit` là dữ liệu tham chiếu, nạp bằng `mock-data/seed/policy_seed.sql` (IT tự chèn qua `AbstractPolicyIT.insertHealthBenefitLimits`).

`config/MigrateDatabase` chỉ chạy Flyway rồi thoát: Job trên Kubernetes chạy nó trước khi thay pod (ADR-0021). Trong cụm, pod tắt Flyway (`SPRING_FLYWAY_ENABLED=false`); chạy ở máy hay Compose thì service vẫn tự migrate khi khởi động.

## Kafka

- Produce qua outbox: `insurbank.policy.premium-due.v1`, `insurbank.claim.approved.v1` (aggregate `Claim`), key `policyId`. Sự kiện ghi ngoài một vết (job phát kỳ phí) tự mở vết mới, tên là loại sự kiện (ADR-0025). `correlation_id` là mã đang có trong MDC; không có thì là `claimId` với `ClaimApproved`, `eventId` với `PremiumDue`. Ghi bằng schema của chính bản code đang chạy, không phải bản mới nhất trên Registry (ADR-0020).
- Consume: `insurbank.payment.succeeded.v1`, `insurbank.payment.failed.v1`, group `policy-service`. DLT: `<topic>.DLT`. Header `kafka_dlt-original-consumer-group` phân biệt khi AI Service cũng consume `payment.succeeded`.

## Test

- Unit: domain, service (kho giả `InMemoryPolicyStore` ghi số transaction cho từng lần ghi; `FakeClaimServices` cho OCR, thẩm định, Payment), consumer mapping, Avro converter; `AiCircuitBreakerTest` chạy client AI như production nối, với `ServiceStubs` và đồng hồ chỉnh được.
- IT (`mvn verify`):
  - `DuePremiumScanIT`: 8 pod × 40 kỳ → mỗi kỳ đúng 1 `PremiumDue`; bỏ qua ngay khi hợp đồng đang bị khóa.
  - `PaymentResultIT`: GRACE → ACTIVE; 10 lần giao lặp đồng thời được xử lý 1 lần; inbox rollback khi lệch dữ liệu; job mất hiệu lực.
  - `PolicyKafkaIT`: outbox → Kafka (`PremiumDue`, `ClaimApproved`), consumer, DLT.
  - `ProducerSchemaIT` (Schema Registry thật): Registry đã có bản mới hơn thì vẫn gửi được, đúng số tiền; DLT cũng vậy.
  - `ClaimSubmissionMetricsIT`, `MonitoringContractIT`: tuổi hồ sơ chờ; mọi số liệu và giá trị nhãn mà rule, dashboard dùng đều có thật; DB treo thì scrape vẫn kịp hạn.
  - `OutboxTracingIT`, `ConsumerTracingIT` (nền `AbstractTracingIT`, vì `@SpringBootTest` mặc định tắt lần vết): mã vết đi qua outbox, Kafka và consumer; mã hỏng trong DB thì sự kiện vẫn được gửi; thư viện lần vết hỏng trong consumer thì không mất sự kiện.
  - `SlowJobIsolationIT`: job chạy bằng scheduler thật; AI chưa trả lời thì `OutboxRelay` và `DuePremiumJob` vẫn chạy, `ClaimSubmissionJob` không chạy chồng lên chính nó.
  - `ClaimApprovalApiIT`: E2 50 luồng × 2 claim → tổng chi đúng 8 triệu; idempotency; quyền theo scope và Fraud Score; CHECK hạn mức; **50 luồng cùng một hóa đơn trên hai hợp đồng → đúng 1 `APPROVED`, 1 `ClaimApproved`**, hạn mức bên thua không đổi.
  - `ClaimSubmissionIT` (AI, Payment, endpoint token giả bằng `support/ServiceStubs`, JDK `HttpServer`): nộp → tự duyệt → `ClaimApproved`; hợp đồng client AI (token, `Content-Length`, body assess); 5 pod × 10 hồ sơ mỗi hồ sơ thẩm định và duyệt một lần; mất hạn giữ; AI 5xx rồi hồi; Payment 404 → `AWAITING_REVIEW`; người duyệt (thiếu số, quá trần, SIU, từ chối, replay, 409, người nộp tự duyệt); trùng hóa đơn (nộp lại, hai hồ sơ cùng qua thẩm định), hóa đơn chưa xác minh không tự duyệt; proxy OCR và 410.
- End-to-end với Payment thật: `tests/e2e` (`make e2e`), xem README ở đó. `ClaimSubmissionEndToEndIT` chạy hồ sơ nộp qua web H1 (tự duyệt), H5 (đặc trưng hành vi → người duyệt), nộp lại hóa đơn đã chi và một hóa đơn vào hai hợp đồng, với AI giả `E2eAiStub`; Policy lấy token ở endpoint token của `E2eIssuer`. Đổi hợp đồng client AI/Payment hay luồng hồ sơ thì chạy lại.
