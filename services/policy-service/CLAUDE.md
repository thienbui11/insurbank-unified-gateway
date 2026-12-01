# Policy Service: ghi chú cho Claude

Đọc kèm `CLAUDE.md` gốc. Thiết kế: ADR-0003, 0005, 0006, `docs/database-schema.md`.

## Trạng thái

`policy.status`: `PENDING_ISSUE`, `ACTIVE`, `GRACE`, `LAPSED`, `CANCELLED`, `EXPIRED`.
`premium_schedule.status`: `SCHEDULED` → `COLLECTING` → `PAID`, hoặc `COLLECTING` → `OVERDUE` → (thu lại) `COLLECTING`. `CANCELLED` khi hợp đồng hủy.

- `ck_schedule_paid`: `PAID` khi và chỉ khi có `paid_at`.
- `uq_schedule_installment (policy_id, installment_no)`.
- Mỗi lần đổi trạng thái hợp đồng ghi `policy_status_history`. `@Version` trên `policy` và `premium_schedule`.

## Luồng chính

1. **`DuePremiumJob`** (`adapter.in.scheduler`): `SELECT ... WHERE status IN ('SCHEDULED','OVERDUE') AND next_attempt_at <= now() ... FOR UPDATE SKIP LOCKED LIMIT n` (dùng `ix_schedule_collectable`). Cùng transaction: `COLLECTING`, `collect_attempts + 1`, ghi outbox `PremiumDue`. Nhiều pod chạy song song không quét trùng.
2. **`PaymentResultConsumer`** (`adapter.in.messaging`): inbox `processed_event` + cập nhật kỳ phí cùng transaction.
   - `PaymentSucceeded` → kỳ `PAID` (`UPDATE ... WHERE id = :id AND status <> 'PAID'`), hợp đồng `GRACE` → `ACTIVE` nếu hết kỳ nợ.
   - `PaymentFailed` → kỳ `OVERDUE`, đặt `next_attempt_at` cho lần thu lại; quá `grace_period_days` thì hợp đồng → `LAPSED`.
3. **Duyệt bồi thường** (Tuần 6): trừ hạn mức còn lại có khóa theo `policyId` (ca E2 trong `docs/claim-mock-data.md`), ghi outbox `ClaimApproved` cùng transaction. `approvedAmount` = min(đề xuất AI, hạn mức còn lại).

## Không làm

- Không gọi Payment qua REST để thu phí (ADR-0003: choreography qua Kafka).
- Không quyết định câu hỏi mở **Q1** (MANUAL_API thu kỳ `COLLECTING`): giữ mặc định "không" cho tới khi Thien chốt.

## Migration

V1-V4 trong `db/migration` là bất biến. Migration tiếp theo: **V5**. Policy không có `db/migration-local`.

## Kafka

- Produce qua outbox: `insurbank.policy.premium-due.v1`, `insurbank.claim.approved.v1`, key `policyId`.
- Consume: `insurbank.payment.succeeded.v1`, `insurbank.payment.failed.v1`, group `policy-service`.
