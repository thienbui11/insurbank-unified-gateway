# Payment Service: ghi chú cho Claude

Đọc kèm `CLAUDE.md` gốc. Thiết kế chi tiết: ADR-0005, 0006, 0007, `docs/database-schema.md`.

## Máy trạng thái `payment.status`

| Từ | Sang | Khi nào |
| --- | --- | --- |
| (mới) | `PENDING` | TX1: INSERT. Chắc chắn **chưa** gọi ngân hàng, retry an toàn |
| `PENDING` | `PROCESSING` | Vẫn TX1, ngay trước khi gọi ngân hàng |
| `PROCESSING` | `SUCCEEDED` | TX2: ngân hàng trả thành công. Bắt buộc có `bank_reference`, `completed_at` |
| `PROCESSING` | `FAILED` | TX2: ngân hàng từ chối (`INSUFFICIENT_FUNDS`, `ACCOUNT_BLOCKED`). Có `failure_code`, `completed_at` |
| `PROCESSING` | `UNKNOWN` | TX2: timeout / lỗi mạng. **Không tự retry**, chờ đối soát |
| `UNKNOWN`, `PROCESSING` treo | `SUCCEEDED` / `FAILED` | Job đối soát hỏi ngân hàng bằng `payment.id` (= `external_ref`) |

Mọi chuyển trạng thái khác ném `InvalidPaymentTransitionException`. Mỗi lần chuyển ghi `payment_status_history`. Chuyển trạng thái nằm trong domain (`Payment.markSucceeded(...)`), không set field từ service.

## Chống trừ trùng

- Partial unique index `uq_payment_active_per_installment`: INSERT trùng (`DataIntegrityViolationException` với tên constraint đó) nghĩa là đã có payment còn hiệu lực → **trả về payment hiện có**, không phải lỗi 500.
- Idempotency HTTP: PK `(client_id, idem_key)`, `request_hash` = SHA-256(method + path + body chuẩn hóa), lease `locked_until` 30 s. Bảng kết quả 422 / 409 + `Retry-After` / replay response: xem ADR-0006. Lỗi 5xx thì xóa bản ghi để client retry.
- Luồng Kafka dùng khóa `autodebit:{premiumScheduleId}:{collectAttempt}`; chi bồi thường dùng `claim:{claimId}`.
- Redis lock `lock:policy:{policyId}`, `tryLock(2s)` không leaseTime (watchdog). Không lấy được lock thì không xử lý, để Kafka giao lại; **không** coi lock là đảm bảo đúng đắn.

## Ngân hàng giả lập (`mock_core_bank`, chỉ profile local/test)

- `MockCoreBankAdapter` hiện thực `CoreBankPort`, idempotent theo `external_ref` (bảng `debit_request`).
- Trừ số dư: `SELECT ... FOR UPDATE` trên `account` (dòng nóng), hoặc UPDATE có điều kiện `WHERE balance >= :amt`. `CHECK (balance >= 0)` là lưới an toàn cuối.
- Mỗi lần trừ ghi `ledger_entry` (direction `D`, category `PREMIUM`). Bảng partition theo tháng: PK `(id, booked_at)`.
- Production thay bằng adapter gọi API core banking; application service không được biết đang dùng bản giả.

## Migration

- `db/migration`: V1-V4 (bất biến). `db/migration-local`: V5 ngân hàng giả lập.
- Migration mới cho production bắt đầu từ **V6**. Bảng chi bồi thường (`disbursement`, consumer `ClaimApproved`) dự kiến Tuần 6.
- Test Testcontainers cần profile `test` có `spring.flyway.locations: classpath:db/migration,classpath:db/migration-local` (tạo `application-test.yml` khi viết IT đầu tiên).

## Kafka

- Consume: `insurbank.policy.premium-due.v1` (thu phí), `insurbank.claim.approved.v1` (chi bồi thường, Tuần 6).
- Produce qua outbox: `insurbank.payment.succeeded.v1`, `insurbank.payment.failed.v1`, key `policyId`.
- `auto.register.schemas: false` ở mặc định; chỉ profile local bật true.
