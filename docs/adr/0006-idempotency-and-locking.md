# ADR-0006: Idempotency-Key, partial unique index và Redis lock

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Bối cảnh

Client retry khi timeout, Kafka giao lặp, nhiều pod cùng xử lý: tất cả có thể dẫn tới trừ tiền hai lần cho cùng một kỳ phí.

## Quyết định

Ba lớp, xếp theo mức độ đảm bảo tăng dần:

1. **Redis distributed lock** (Redisson) theo `lock:policy:{policyId}`, `tryLock(2s)` không đặt leaseTime để watchdog tự gia hạn. Mục đích: **giảm tranh chấp**, không phải đảm bảo đúng đắn.
2. **Bảng `idempotency_key`** PK `(client_id, idem_key)`, có `request_hash` (SHA-256 của method + path + body chuẩn hóa) và `locked_until` (lease 30 s). `client_id` lấy từ JWT. Luồng Kafka dùng khóa nghiệp vụ `autodebit:{premiumScheduleId}:{collectAttempt}`.
3. **Partial unique index** `uq_payment_active_per_installment` trên `payment(premium_schedule_id) WHERE status IN ('PENDING','PROCESSING','SUCCEEDED','UNKNOWN')`: **chốt cuối cùng**, chặn mọi đường vào (API, Kafka, script tay).

Thêm `@Version` (optimistic lock) trên `payment`, `premium_schedule`, `policy` cho chuyển trạng thái; `SELECT ... FOR UPDATE` (pessimistic) cho số dư tài khoản ngân hàng giả lập vì đó là dòng "nóng".

Bảng xử lý `INSERT ... ON CONFLICT DO NOTHING` vào `idempotency_key`:

| Kết quả | Ý nghĩa | HTTP |
| --- | --- | --- |
| Chèn được 1 dòng | Request đầu tiên | Theo kết quả |
| Trùng, `request_hash` khác | Cùng key, khác nội dung | 422 |
| Trùng, `COMPLETED` | Trả lại response đã lưu | Như lần đầu |
| Trùng, `IN_PROGRESS`, lease còn hạn | Request đầu đang chạy | 409 + `Retry-After` |
| Trùng, `IN_PROGRESS`, lease hết hạn | Tiếp quản bằng UPDATE có điều kiện | Theo kết quả |

Chỉ lưu response 2xx và lỗi nghiệp vụ 4xx. Lỗi 5xx xóa bản ghi để client retry; nếu tiền đã bị trừ, lần retry sẽ chạm partial unique index.

## Hệ quả

- Tích cực: Redis mất lock (GC pause, failover) không gây trừ trùng vì DB vẫn chặn; `version` đóng vai trò fencing token.
- Tiêu cực: thêm một bảng và job dọn `expires_at`.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Chỉ Redis lock / chỉ Redis lưu idempotency | Redis có thể mất dữ liệu khi failover; không nằm trong transaction tiền |
| `SERIALIZABLE` toàn cục | Tăng lỗi serialization và retry, không thêm an toàn khi đã có constraint |

## Câu trả lời phỏng vấn

> Redis lock chỉ để giảm tranh chấp. Tính đúng đắn đến từ ràng buộc trong cùng database với giao dịch: idempotency key và partial unique index mỗi kỳ phí chỉ một payment còn hiệu lực.
