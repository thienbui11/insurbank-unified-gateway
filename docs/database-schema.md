# Database schema: Payment & Policy

Nguồn sự thật là các file Flyway trong từng service; tài liệu này giải thích **vì sao** schema như vậy. Quy ước chung G1 đến G7 đã chốt ở [ADR-0008](adr/0008-data-conventions.md).

## Bản đồ migration

| Service | File | Nội dung |
| --- | --- | --- |
| Policy | [`V1__policy.sql`](../services/policy-service/src/main/resources/db/migration/V1__policy.sql) | `product`, `policy`, `policy_status_history` |
| Policy | [`V2__premium_schedule.sql`](../services/policy-service/src/main/resources/db/migration/V2__premium_schedule.sql) | Lịch kỳ phí, partial index cho job quét |
| Policy | [`V3__outbox.sql`](../services/policy-service/src/main/resources/db/migration/V3__outbox.sql) | Outbox phát `PremiumDue` |
| Policy | [`V4__processed_event.sql`](../services/policy-service/src/main/resources/db/migration/V4__processed_event.sql) | Inbox nhận `PaymentSucceeded/Failed` |
| Policy | [`V5__claim.sql`](../services/policy-service/src/main/resources/db/migration/V5__claim.sql) | Hạn mức bồi thường (`product_benefit_limit`, `claim_limit`) và claim đã quyết định (`claim`) |
| Policy | [`V6__claim_submission.sql`](../services/policy-service/src/main/resources/db/migration/V6__claim_submission.sql) | `product.rules_version`; hồ sơ nộp qua web `claim_submission` (OCR → thẩm định → quyết định, hạn giữ của job) và `claim_submission_history` |
| Policy | [`V7__claim_invoice_fingerprint.sql`](../services/policy-service/src/main/resources/db/migration/V7__claim_invoice_fingerprint.sql) | Dấu vân tay hóa đơn ở `claim` và `claim_submission`, mức kiểm tra `invoice_check`; một hóa đơn tối đa một claim được duyệt (ADR-0017) |
| Policy | [`V8__claim_four_eyes.sql`](../services/policy-service/src/main/resources/db/migration/V8__claim_four_eyes.sql) | Một người không chi được hồ sơ một mình (ADR-0022): ràng buộc trên `claim_submission` và `claim` |
| Policy | [`V9__claim_review_queue_index.sql`](../services/policy-service/src/main/resources/db/migration/V9__claim_review_queue_index.sql) | `ix_claim_submission_awaiting (created_at, id) WHERE status = 'AWAITING_REVIEW'`: hàng chờ duyệt chỉ đọc hồ sơ đang chờ, dù bảng có bao nhiêu hồ sơ đã xong |
| Payment | [`V1__payment.sql`](../services/payment-service/src/main/resources/db/migration/V1__payment.sql) | `payment`, partial unique index chống trừ trùng, lịch sử trạng thái |
| Payment | [`V2__idempotency_key.sql`](../services/payment-service/src/main/resources/db/migration/V2__idempotency_key.sql) | Idempotency-Key với lease |
| Payment | [`V3__outbox.sql`](../services/payment-service/src/main/resources/db/migration/V3__outbox.sql) | Outbox phát kết quả thanh toán |
| Payment | [`V4__processed_event.sql`](../services/payment-service/src/main/resources/db/migration/V4__processed_event.sql) | Inbox nhận `PremiumDue` |
| Payment | [`V6__housekeeping_indexes.sql`](../services/payment-service/src/main/resources/db/migration/V6__housekeeping_indexes.sql) | Index cho job dọn outbox `SENT` / inbox (`CREATE INDEX CONCURRENTLY`, chạy ngoài transaction) |
| Payment | [`V7__payment_schedule_index.sql`](../services/payment-service/src/main/resources/db/migration/V7__payment_schedule_index.sql) | `ix_payment_schedule (premium_schedule_id, created_at DESC)`: MANUAL_API tìm payment mới nhất của kỳ (ADR-0013) |
| Payment | [`V8__disbursement.sql`](../services/payment-service/src/main/resources/db/migration/V8__disbursement.sql) | `disbursement` (lệnh chi bồi thường từ `ClaimApproved`), unique `claim:{claimId}`, lịch sử trạng thái |
| Payment | [`V11__disbursement_retry.sql`](../services/payment-service/src/main/resources/db/migration/V11__disbursement_retry.sql) | Chi lại khoản bồi thường thất bại (ADR-0023): `retry_of`, `requested_by`, mỗi hồ sơ một lệnh chi chưa thất bại |
| Payment (local/test) | [`V5__mock_core_bank.sql`](../services/payment-service/src/main/resources/db/migration-local/V5__mock_core_bank.sql) | Ngân hàng giả lập: tài khoản, `debit_request`, sổ cái partition theo tháng |
| Payment (local/test) | [`V9__mock_core_bank_credit.sql`](../services/payment-service/src/main/resources/db/migration-local/V9__mock_core_bank_credit.sql) | Ngân hàng giả lập nhận lệnh ghi có: `credit_request` idempotent theo `external_ref` |
| Payment (local/test) | [`V10__mock_core_bank_account_opened.sql`](../services/payment-service/src/main/resources/db/migration-local/V10__mock_core_bank_account_opened.sql) | `account.opened_on` (tuổi tài khoản cho đặc trưng hành vi) |

`V5`, `V9`, `V10` nằm ở `db/migration-local` và chỉ được thêm vào `spring.flyway.locations` ở profile `local`/`test`. Migration production tiếp theo: Policy `V9`, Payment `V12`.

## Mô hình dữ liệu

```mermaid
erDiagram
    PRODUCT ||--o{ POLICY : "product_code"
    POLICY ||--o{ PREMIUM_SCHEDULE : "policy_id"
    POLICY ||--o{ POLICY_STATUS_HISTORY : "policy_id"
    PRODUCT ||--o{ PRODUCT_BENEFIT_LIMIT : "product_code"
    POLICY ||--o{ CLAIM_LIMIT : "policy_id"
    POLICY ||--o{ CLAIM : "policy_id"
    POLICY ||--o{ CLAIM_SUBMISSION : "policy_id"
    CLAIM_SUBMISSION ||--o{ CLAIM_SUBMISSION_HISTORY : "submission_id"
    CLAIM_SUBMISSION ||..o| CLAIM : "claim_id (logic, cùng DB)"
    PAYMENT ||--o{ PAYMENT_STATUS_HISTORY : "payment_id"
    PREMIUM_SCHEDULE ||..o{ PAYMENT : "premium_schedule_id (logic, khác DB)"
    ACCOUNT ||--o{ DEBIT_REQUEST : "account_id"
    ACCOUNT ||--o{ LEDGER_ENTRY : "account_id"
    PAYMENT ||..|| DEBIT_REQUEST : "id = external_ref (logic)"
    DISBURSEMENT ||--o{ DISBURSEMENT_STATUS_HISTORY : "disbursement_id"
    CLAIM ||..o{ DISBURSEMENT : "claim_id (logic, khác DB)"
    DISBURSEMENT |o--o| DISBURSEMENT : "retry_of"
    ACCOUNT ||--o{ CREDIT_REQUEST : "account_id"
    DISBURSEMENT ||..|| CREDIT_REQUEST : "id = external_ref (logic)"
```

Đường nét đứt là tham chiếu logic bằng UUID, **không có foreign key** vì nằm ở database khác (Database-per-Service).

## Những điểm cần nhớ khi phỏng vấn

| Thiết kế | Chặn được lỗi gì |
| --- | --- |
| `uq_payment_active_per_installment` (partial unique) | Hai payment cùng "còn hiệu lực" cho một kỳ phí, bất kể đi từ API, Kafka hay script tay |
| `ck_schedule_paid`: `(status = 'PAID') = (paid_at IS NOT NULL)` | Kỳ "PAID" không có thời điểm thanh toán |
| `ck_payment_terminal`, `ck_payment_succeeded_ref` | Payment thành công mà không có mã giao dịch ngân hàng |
| `account.balance >= 0` | Số dư âm khi code kiểm tra thiếu |
| `version` + `@Version` | Lost update khi hai luồng cùng đổi trạng thái |
| `FOR UPDATE SKIP LOCKED` trong job | Nhiều pod quét cùng một kỳ phí / cùng một bản ghi outbox |
| `idempotency_key` PK `(client_id, idem_key)` + `request_hash` | Client retry trừ tiền lần hai; dùng lại key cho request khác |
| `processed_event` PK `(consumer_group, event_id)` | Kafka giao lặp làm xử lý hai lần |
| `ledger_entry` partition theo tháng | Truy vấn 3 tháng quét toàn bảng; PK phải chứa `booked_at` |
| `ck_claim_limit_used`: `used_amount <= limit_amount` | Trừ hạn mức bồi thường quá mức khi code sai (lưới cuối sau khóa dòng `policy`) |
| `uq_claim_claim_id`, `uq_claim_request_key (client_id, idempotency_key)` | Một hồ sơ bồi thường được quyết định (và chi) hai lần |
| `ck_claim_amounts`, `ck_claim_full_approve`, `ck_claim_fraud_score` | Duyệt quá số AI đề xuất; ghi `APPROVE` khi đã bị cắt; duyệt chi hồ sơ SIU (Fraud Score >= 60) |
| `uq_claim_approved_per_invoice` (partial unique, `WHERE status = 'APPROVED'`) | Một hóa đơn được chi hai lần, kể cả khi nộp vào hai hợp đồng qua hai pod. Claim `REJECTED` không chiếm hóa đơn; `NULL` (không đọc được định danh) không đụng nhau |
| `ck_claim_auto_has_invoice` (`NOT VALID`) | Tự duyệt một claim không có dấu vân tay hóa đơn. `NOT VALID` vì claim trước V7 không có; dòng mới vẫn bị kiểm |
| `ck_claim_submission_invoice` | Hồ sơ ghi "đọc được hóa đơn" mà không có dấu vân tay, hoặc ngược lại |
| `ck_claim_submission_four_eyes` (`NOT VALID`) | Người nộp tự duyệt hay tự từ chối hồ sơ của mình, kể cả qua pod bản cũ lúc triển khai. Dòng có từ trước V8 giữ nguyên để kiểm toán |
| `ck_claim_manual_from_submission` (`NOT VALID`) | Người duyệt tự khai một claim qua `/approval` của pod bản cũ: claim ghi tên người duyệt phải đi từ một hồ sơ đã nộp |
| `uq_claim_submission_request_key`, `uq_claim_submission_review_key` | Nộp một hồ sơ hai lần khi client gửi lại; một lần bấm "Duyệt" được ghi cho hai hồ sơ |
| `ck_claim_submission_due`, `ck_claim_submission_lease`, `ck_claim_submission_assessed`, `ck_claim_submission_decided` | Hồ sơ chờ xử lý mà không có hạn (job không bao giờ nhặt); hạn giữ nửa vời; duyệt khi chưa có báo cáo thẩm định |
| `uq_disbursement_idempotency` + `ck_disbursement_key` (`claim:{claim_id}` ở lần đầu, `retry:{retry_of}` khi chi lại) | Hai lần chi đầu cho một claim khi `ClaimApproved` bị giao lặp hoặc phát lại với `eventId` khác; hai lệnh chi lại cho cùng một lần thất bại khi nhiều người cùng bấm |
| `uq_disbursement_active_per_claim` (partial unique, `WHERE status <> 'FAILED'`) | Một claim có hai lệnh chi còn hiệu lực, bất kể đi từ Kafka, API hay câu SQL chi tay |
| `ck_disbursement_requested_by` | Lệnh chi lại không ghi ai bấm |
| `ck_disbursement_succeeded_ref`, `ck_disbursement_failed_code`, `ck_disbursement_terminal` | Lệnh chi "thành công" không có mã giao dịch ngân hàng; lệnh `UNKNOWN` bị coi là đã chốt |
| `debit_request` tách khỏi `ledger_entry` | UNIQUE trên bảng partition phải chứa cột partition, nên idempotency phía ngân hàng đặt ở bảng nhỏ riêng |

## Chọn cơ chế khóa

| Kỹ thuật | Dùng ở đâu | Vì sao |
| --- | --- | --- |
| Optimistic (`@Version`) | Trạng thái `payment`, `premium_schedule`, `policy` | Ít xung đột, không giữ khóa |
| Pessimistic (`SELECT ... FOR NO KEY UPDATE`) | Dòng `policy` khi duyệt claim (ca E2), khi nhận kết quả thu phí, khi xét mất hiệu lực | Mọi quyết định về một hợp đồng đi tuần tự; claim thứ hai đọc hạn mức đã trừ của claim thứ nhất, không phải retry |
| Pessimistic (`SELECT ... FOR UPDATE`) | Số dư `mock_core_bank.account` | Dòng "nóng": nhiều khoản trích cùng một tài khoản; optimistic sẽ thất bại và retry hàng loạt |
| `FOR UPDATE SKIP LOCKED` | `DuePremiumJob`, `OutboxRelay` | Chia việc cho nhiều pod như một hàng đợi |
| `SKIP LOCKED` + hạn giữ (`lease_token`, `lease_until`) | `ClaimSubmissionJob` | Gọi AI tới 2 phút nên không giữ transaction/khóa dòng: nhận hồ sơ bằng một câu UPDATE tự commit, ghi kết quả bằng `WHERE lease_token = ?`; pod chết thì hạn giữ hết và pod khác nhận lại |
| `INSERT ... ON CONFLICT DO NOTHING` trên unique index | Claim được duyệt, theo hóa đơn; lệnh chi, theo claim | Hai hợp đồng khác nhau không chung dòng nào để khóa. Bên đến sau chờ ở index tới khi bên trước commit rồi nhận 0 dòng; không có exception nên transaction dùng tiếp được. Đây là điểm chờ duy nhất sau khóa `policy`: mỗi transaction chỉ ghi một claim và bên đang giữ không chờ bên kia, nên không thành vòng |
| Conditional UPDATE | `... SET balance = balance - :amt WHERE id = :id AND balance >= :amt` | Một câu lệnh, không race, khi chỉ cần kiểm tra số dư |
| Redis lock (Redisson) | Bao quanh use case auto-debit theo `policyId` | Giảm tranh chấp giữa pod; không phải cơ chế đảm bảo đúng đắn |

Isolation giữ mặc định `READ COMMITTED`: các bất biến quan trọng đã có unique index, `CHECK` và `FOR UPDATE` bảo vệ; `SERIALIZABLE` chỉ thêm lỗi serialization và retry.

## Truy vấn quan trọng

```sql
-- Tổng hợp 3 tháng cho Cross-sell (chỉ gửi bản tổng hợp sang AI: data minimization)
SELECT category, count(*) AS txn_count, sum(amount) AS total_amount, max(booked_at) AS last_txn_at
FROM mock_core_bank.ledger_entry
WHERE account_id = ANY(:accountIds)
  AND direction = 'D'
  AND booked_at >= now() - INTERVAL '3 months'     -- partition pruning
GROUP BY category
ORDER BY total_amount DESC;
```

```sql
-- PaymentResultConsumer (Policy), cùng transaction với INSERT processed_event
UPDATE policy.premium_schedule
SET status = 'PAID', paid_at = now(), last_payment_id = :paymentId,
    version = version + 1, updated_at = now()
WHERE id = :scheduleId AND status <> 'PAID';
```

## Cột `outbox_event.headers`

JSONB, không có `CHECK` định dạng. `correlation_id` được chép nguyên ra header Kafka. `traceparent` (ADR-0025) là mã vết lúc ghi sự kiện: `OutboxRelay` nối tiếp nó và gửi mã của span mới. Thiếu hoặc hỏng thì sự kiện vẫn được gửi, chỉ mất vết.

## Bảo trì

- Job dọn `idempotency_key` theo `expires_at` (theo lô, `LIMIT 5000`).
- Job dọn `outbox_event` đã `SENT` quá 7 ngày; `processed_event` quá 30 ngày (lớn hơn thời gian retention của topic). Payment: `HousekeepingJob` (03:30 hằng ngày, lô 5000 dòng, `FOR UPDATE SKIP LOCKED`, index ở V6). Outbox `NEW`/`FAILED` không bao giờ bị xóa tự động. Sự kiện cũ hơn 30 ngày bị giao lại vẫn không trừ tiền hai lần vì use case tra `payment.idempotency_key` trước, và payment không bị xóa.
- Tạo trước partition `ledger_entry` cho tháng tiếp theo (job hoặc `pg_partman`); partition `DEFAULT` là lưới an toàn, cần cảnh báo nếu có dòng rơi vào.
