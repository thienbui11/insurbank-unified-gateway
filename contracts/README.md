# Contracts

Nguồn sự thật duy nhất cho giao tiếp giữa các service. Java và Python **không** chia sẻ code, chỉ chia sẻ thư mục này.

## events/ (Avro)

| File | Topic | Producer | Consumer | Key |
| --- | --- | --- | --- | --- |
| `PremiumDue.avsc` | `insurbank.policy.premium-due.v1` | Policy | Payment | `policyId` |
| `PaymentSucceeded.avsc` | `insurbank.payment.succeeded.v1` | Payment | Policy, AI | `policyId` |
| `PaymentFailed.avsc` | `insurbank.payment.failed.v1` | Payment | Policy | `policyId` |
| `ClaimApproved.avsc` | `insurbank.claim.approved.v1` | Policy | Payment | `policyId` |

Quy tắc (ADR-0004):

1. Compatibility **BACKWARD**: field mới phải có `default`; không đổi tên hay xóa field bắt buộc.
2. Thay đổi không tương thích → schema mới trong namespace `v2` và topic mới `.v2`, chạy song song trong thời gian chuyển đổi.
3. Tiền: `decimal(19,2)`. Thời điểm: `timestamp-millis` UTC. Ngày: `date`. Id: `uuid`.
4. Giá trị dạng danh mục (`channel`, `failureCode`, `decision`) dùng `string` thay vì Avro `enum`: thêm giá trị mới không làm consumer cũ lỗi khi đọc.
5. Metadata truyền qua header Kafka: `event_id`, `event_type`, `traceparent`, `correlation_id`.

Sinh code:

- Java: `avro-maven-plugin` trong `pom.xml` của payment-service và policy-service đọc `../../contracts/events`.
- Python: dùng trực tiếp file `.avsc` với `confluent_kafka.schema_registry.avro.AvroDeserializer`.

## openapi/

| File | Service | Ghi chú |
| --- | --- | --- |
| `payment.yaml` | Payment | `POST /v1/payments` bắt buộc header `Idempotency-Key` |
| `policy.yaml` | Policy | Tra cứu hợp đồng và lịch kỳ phí |
| `ai-service.yaml` | AI | OCR, thẩm định bồi thường, cross-sell |

Bản OpenAPI hiện là khung (Tuần 0). Endpoint chi tiết bổ sung khi làm từng use case; lỗi luôn theo RFC 9457 `application/problem+json`.
