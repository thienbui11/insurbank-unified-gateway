# ADR-0005: Transactional Outbox + Inbox

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Bối cảnh

Sau khi trừ tiền thành công, Payment phải cập nhật DB **và** phát sự kiện lên Kafka. Hai hệ thống không chung transaction (dual-write): có thể commit DB rồi crash trước khi gửi Kafka (mất sự kiện), hoặc gửi Kafka rồi rollback DB (sự kiện ma).

## Quyết định

- **Outbox:** trong cùng transaction nghiệp vụ, ghi một dòng vào `outbox_event` (payload JSONB). `OutboxRelay` đọc theo lô `SELECT ... WHERE status='NEW' ORDER BY created_at LIMIT 100 FOR UPDATE SKIP LOCKED`, serialize Avro, gửi Kafka (`acks=all`, `enable.idempotence=true`), rồi đánh dấu `SENT`.
- **Inbox:** consumer ghi `processed_event(consumer_group, event_id)` trong cùng transaction với thay đổi nghiệp vụ; trùng khóa chính thì bỏ qua message.
- `outbox_event.id` chính là `event_id` trong header Kafka.
- Payload lưu **JSONB**, không lưu Avro bytes: serialize cần gọi Schema Registry, và nếu làm trong transaction nghiệp vụ thì Registry sập sẽ làm thu phí sập theo.

## Hệ quả

- Tích cực: at-least-once giữa DB và Kafka; kết hợp Inbox cho hiệu quả *effectively-once*.
- Tiêu cực: độ trễ thêm (chu kỳ poll của relay); bảng outbox cần dọn định kỳ.
- Việc kèm theo: metric "tuổi bản ghi NEW cũ nhất" để cảnh báo relay bị kẹt.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Gửi Kafka trực tiếp trong `@Transactional` | Dual-write, mất hoặc thừa sự kiện khi lỗi giữa chừng |
| Kafka transactions (exactly-once) | Không bao trùm transaction PostgreSQL |
| Debezium CDC đọc WAL | Tốt cho production lớn, nhưng thêm Kafka Connect; có thể nâng cấp sau mà không đổi schema outbox |

## Câu trả lời phỏng vấn

> Không có transaction chung giữa Postgres và Kafka, nên ghi sự kiện vào bảng outbox cùng transaction nghiệp vụ, relay gửi sau. Relay có thể gửi lặp nên consumer phải idempotent bằng bảng inbox theo event_id.
