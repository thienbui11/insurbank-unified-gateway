# Policy Service: ghi chú cho Claude

Đọc kèm `CLAUDE.md` gốc. Thiết kế: ADR-0003, 0005, 0006, 0011, **0014** (thu lại, ân hạn, mất hiệu lực), `docs/database-schema.md`.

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
   - Metric `policy.payment.results{event,outcome}`; outcome `needsAttention()` là tín hiệu cảnh báo vận hành.
4. **`PolicyLapseJob`** (00:15 giờ Việt Nam) → `LapseOverduePoliciesService`: hợp đồng `GRACE` có kỳ nợ cũ nhất đã qua `due_date + grace_period_days` → `LAPSED`. Một transaction cho mỗi hợp đồng, khóa dòng `policy` như consumer.
5. **Kafka lỗi** (`KafkaConsumerConfig`, ADR-0011): retry vô hạn có backoff; `InvalidMessageException`, `InconsistentPaymentResultException`, lỗi deserialize → `<topic>.DLT`.

## Duyệt bồi thường (Tuần 9, PR 9a)

Thiết kế: [`docs/plans/2026-12-18-claim-payout-week9-design.md`](../../docs/plans/2026-12-18-claim-payout-week9-design.md).

- `POST /v1/claims/{claimId}/approval` (`ClaimController`) → `ApproveClaimService`, một transaction:
  1. tìm claim theo (`client_id`, `Idempotency-Key`) ngoài transaction (đường nhanh cho gửi lại);
  2. kiểm quyền theo Fraud Score (`ApprovalChannel`): `claims:approve:auto` < 30, `claims:approve` < 60;
  3. **khóa dòng `policy`**, tìm lại theo `claimId` và khóa idempotency;
  4. hợp đồng `ACTIVE`/`GRACE`, ngày sự kiện trong thời hạn, quyền lợi đúng nghiệp vụ, có cấu hình hạn mức;
  5. `claim_limit` của năm hợp đồng chứa ngày sự kiện (mở lười), `approved = min(đề xuất, còn lại)`;
  6. INSERT `claim`, outbox `ClaimApproved` nếu `APPROVED`.
- Hết hạn mức: claim `REJECTED` (`LIMIT_EXHAUSTED`), trả 201, không có sự kiện. Từ chối vì quyền, hợp đồng, quyền lợi (`ClaimRefusal`): không ghi gì.
- Năm hợp đồng tính theo mốc kỷ niệm `effective_date` (`PolicyCoverage.policyYearOf`, xử lý 29/02).
- Tài khoản nhận tiền = `policy.debit_account_ref`; `approvedBy` = `system:auto` hoặc `sub` của JWT.
- `decidedAt` cắt về micro giây trước khi lưu để lần gửi lại trả đúng giá trị lần đầu.

Ngày nghiệp vụ (ân hạn, cron) theo `insurbank.premium-collection.business-zone` = Asia/Ho_Chi_Minh, không theo UTC.

## Thứ tự khóa (đừng đổi nếu chưa nghĩ kỹ)

- Consumer và job mất hiệu lực: khóa `policy` (chờ) → đọc/ghi `premium_schedule` (optimistic lock).
- Duyệt claim: khóa `policy` (chờ) → đọc/ghi `claim_limit` (version) → INSERT `claim`, `outbox_event`.
- `DuePremiumJob`: khóa `premium_schedule` rồi `policy`, nhưng **cả hai đều SKIP LOCKED**, không bao giờ chờ, nên không deadlock dù ngược thứ tự.
- Job và consumer cùng đổi một kỳ: bên commit sau bị optimistic lock từ chối, consumer giao lại và đọc trạng thái mới.

## Còn lại

- Phát hành hợp đồng, sinh lịch kỳ phí, API tra cứu (`contracts/openapi/policy.yaml`, gồm `remaining-limit` cho tuần 10), job dọn outbox/inbox (giống `HousekeepingJob` của Payment).
- Hoàn hạn mức khi chi tiền thất bại hẳn (ngoài phạm vi tuần 9).
- Câu hỏi mở Q3 (hoàn tiền) và Q4 (kỳ đầu của `PENDING_ISSUE`) trong `docs/architecture.md`.

## Không làm

- Không gọi Payment qua REST để thu phí (ADR-0003: choreography qua Kafka).
- Không quyết định câu hỏi mở **Q1** (MANUAL_API thu kỳ `COLLECTING`): giữ mặc định "không" cho tới khi Thien chốt.
- Không tự khôi phục hợp đồng `LAPSED` khi nhận được tiền: khôi phục là thủ tục riêng.

## Migration

V1-V5 trong `db/migration` là bất biến. Migration tiếp theo: **V6**. Policy không có `db/migration-local`. Bảng `product_benefit_limit` là dữ liệu tham chiếu, nạp bằng `mock-data/seed/policy_seed.sql` (IT tự chèn qua `AbstractPolicyIT.insertHealthBenefitLimits`).

## Kafka

- Produce qua outbox: `insurbank.policy.premium-due.v1`, `insurbank.claim.approved.v1` (aggregate `Claim`), key `policyId`.
- Consume: `insurbank.payment.succeeded.v1`, `insurbank.payment.failed.v1`, group `policy-service`. DLT: `<topic>.DLT`. Header `kafka_dlt-original-consumer-group` phân biệt khi AI Service cũng consume `payment.succeeded`.

## Test

- Unit: domain, service (kho giả `InMemoryPolicyStore` ghi số transaction cho từng lần ghi), consumer mapping, Avro converter.
- IT (`mvn verify`):
  - `DuePremiumScanIT`: 8 pod × 40 kỳ → mỗi kỳ đúng 1 `PremiumDue`; bỏ qua ngay khi hợp đồng đang bị khóa.
  - `PaymentResultIT`: GRACE → ACTIVE; 10 lần giao lặp đồng thời được xử lý 1 lần; inbox rollback khi lệch dữ liệu; job mất hiệu lực.
  - `PolicyKafkaIT`: outbox → Kafka (`PremiumDue`, `ClaimApproved`), consumer, DLT.
  - `ClaimApprovalApiIT`: E2 50 luồng × 2 claim → tổng chi đúng 8 triệu; idempotency; quyền theo scope và Fraud Score; CHECK hạn mức.
- End-to-end với Payment thật: `tests/e2e` (`make e2e`), xem README ở đó.
