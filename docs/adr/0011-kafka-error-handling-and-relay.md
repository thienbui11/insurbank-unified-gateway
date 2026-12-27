# ADR-0011: Inbox trong TX1, retry/DLT cho consumer, phân loại lỗi của OutboxRelay

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Bối cảnh

ADR-0005 chốt outbox/inbox, ADR-0006 chốt Redis lock, nhưng chưa nói ba điều cần có khi hiện thực `PremiumDueConsumer` và `OutboxRelay`:

1. Auto-debit có **hai** transaction kẹp lời gọi ngân hàng (ADR-0007). Inbox "cùng transaction với thay đổi nghiệp vụ" là transaction nào? Sơ đồ ở `architecture.md` từng vẽ inbox là một transaction riêng đứng trước: commit inbox rồi pod chết trước TX1 thì lần giao lại bị bỏ qua và kỳ phí **không bao giờ được thu**.
2. Spring Kafka mặc định retry 10 lần liền rồi **bỏ qua** message: một lần DB chậm vài giây là mất lệnh thu phí.
3. Relay gặp lỗi thì giữ `NEW` hay chuyển `FAILED`? Kafka sập 5 phút không được biến cả hàng đợi thành `FAILED`; một payload hỏng cũng không được chiếm chỗ mãi.

## Quyết định

**Inbox nằm trong TX1**, cùng commit với INSERT payment `PENDING → PROCESSING`. `INSERT ... ON CONFLICT DO NOTHING` (không ném lỗi, transaction vẫn dùng tiếp được). Pod chết sau TX1 để lại payment `PROCESSING` cho job đối soát, đúng như timeout ngân hàng.

**Consumer: phân loại lỗi** (`KafkaConsumerConfig`):

| Lỗi | Xử lý |
| --- | --- |
| Tạm thời: lock bận, DB/Redis lỗi, lỗi không lường trước | Retry **vô hạn**, backoff mũ 1 s → 60 s. Partition đứng chờ, giữ thứ tự theo `policyId`; consumer lag là tín hiệu cảnh báo |
| Không deserialize được | Không retry, sang `<topic>.DLT` nguyên byte gốc |
| Đọc được nhưng dữ liệu sai (`InvalidMessageException`) | Không retry, sang `<topic>.DLT` (Avro, subject `<topic>.DLT-value`) |

Ack từng record (`ack-mode: record`), `max-poll-records: 20` vì mỗi record có thể chờ ngân hàng vài giây.

**Redis sập: fail-closed.** Không lấy được Redis lock vì Redis lỗi (khác với lock bận) thì use case không chạy: chưa ghi inbox, chưa tạo payment, chưa gọi ngân hàng. Lỗi nổi lên như mọi lỗi tạm thời, Kafka giao lại theo backoff tới khi Redis hồi phục. Job đối soát (ADR-0012) cũng vậy: payment giữ nguyên, lượt sau chạy lại. Không có chế độ "chạy không lock khi Redis sập".

Lý do: inbox và partial unique index đã đủ chống trừ trùng cho **một kỳ phí** (`AutoDebitWithoutRedisLockIT`), nhưng lock theo `policyId` còn xếp hàng mọi lệnh thu của **một hợp đồng** qua nhiều kênh (thu tự động, `MANUAL_API`, đối soát), điều mà ràng buộc DB theo kỳ phí không làm được. Lệnh chi bồi thường không dùng lock này: ghi có không phải kiểm tra số dư, và khóa `claim:{claimId}` đã chống chi trùng (Javadoc của `ExecuteDisbursementService`). Thu phí chậm vài phút có thời gian ân hạn của hợp đồng che chắn; chạy thiếu một lớp bảo vệ trên lệnh tiền thì không.

**Relay: phân loại lỗi** (`OutboxRelay`):

| Lỗi | Trạng thái dòng outbox |
| --- | --- |
| Kafka / Schema Registry (timeout, mất kết nối) | Giữ `NEW`, `attempts + 1`, `last_error`; lô dừng ngay, lần poll sau gửi lại |
| Payload không chuyển được sang Avro theo schema hợp đồng | `FAILED` ngay (dữ liệu không tự sửa được), log ERROR |

Relay gửi Kafka **khi đang giữ khóa dòng** `FOR UPDATE SKIP LOCKED` (ADR-0005), với mọi lần chờ có giới hạn: `max.block.ms=5000`, `delivery.timeout.ms=10000`, chờ ack cả lô tối đa 10 s.

## Hệ quả

- Tích cực: không có đường nào làm một lệnh thu phí tự biến mất; message hỏng không làm kẹt partition; Kafka sập không làm hỏng outbox.
- Tiêu cực: một lỗi lặp lại mãi (bug) làm đứng một partition tới khi sửa (cố ý: dừng còn hơn bỏ qua lệnh tiền). DLT cần quy trình đọc và phát lại thủ công. Redis sập là thu phí dừng toàn bộ, nên Redis production phải có HA (Sentinel/Cluster) và cảnh báo riêng.
- Việc kèm theo: CI đăng ký subject `insurbank.policy.premium-due.v1.DLT-value` (cùng schema `PremiumDue`) như mọi subject khác (Tuần 11); cảnh báo theo consumer lag và metric `outbox.oldest.new.age`; job dọn `processed_event` > 30 ngày, `outbox_event` `SENT` > 7 ngày.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Inbox ở transaction riêng trước TX1 | Mất sự kiện nếu pod chết giữa hai commit |
| Inbox ở TX2 | Đường replay (payment đã có) không có TX2, phải thêm transaction riêng; không thêm an toàn vì use case đã idempotent |
| Retry có giới hạn rồi DLT cho mọi lỗi | DB/Redis chập chờn vài phút sẽ đẩy cả loạt lệnh thu hợp lệ vào DLT |
| Retry topic không chặn (`@RetryableTopic`) | Phá thứ tự theo `policyId`; thêm nhiều topic |
| Relay: `FAILED` sau N lần thử | Kafka sập vài phút làm cả hàng đợi `FAILED` |
| Redis sập thì fail-open (chạy không lock, dựa vào ràng buộc DB) | Vẫn không trừ trùng một kỳ phí, nhưng lệnh thu giữa các kênh của cùng hợp đồng không còn xếp hàng; thu chậm vài phút rẻ hơn |
| Relay: thêm trạng thái `SENDING` + lease, gửi ngoài transaction | Cần migration V6 và job thu hồi lease; SKIP LOCKED đã đủ cho quy mô này |

## Câu trả lời phỏng vấn

> Inbox ghi cùng commit với ý định trừ tiền, nên không có thời điểm nào sự kiện "đã nhận" mà nghiệp vụ chưa ghi. Lỗi tạm thời thì retry vô hạn để không lệnh tiền nào tự biến mất, còn message hỏng thì vào DLT để không làm kẹt partition.
