# Gây sự cố thật để đo thời gian phát hiện (tuần 11, 24/12/2026)

> Dữ liệu giả lập, một lần chạy, một máy. Báo cáo trả lời một câu: khi dòng tiền hỏng, cảnh báo có bật không và sau bao lâu. Thời gian lệch vài giây giữa các lần chạy là bình thường.

Theo [thiết kế giám sát](../plans/2026-12-24-observability-week11-design.md), mục 5. Quyết định: [ADR-0018](../adr/0018-tested-alert-rules-and-committed-lag.md). Cách xử lý từng cảnh báo: [runbook](../runbook-alerts.md).

## Điều kiện chạy

- Policy và Payment (profile `local`) chạy bằng jar trên máy host; Kafka, Schema Registry, Redis, hai PostgreSQL, Prometheus 3.13.7, Grafana 13.4.1 và kafka-exporter 1.12.0 trong Docker. Không chạy Gateway, AI Service, Ollama.
- Prometheus đo và đánh giá rule mỗi 15 giây. Trạng thái cảnh báo được hỏi mỗi 3 giây qua API, nên thời điểm dưới đây chính xác tới vài giây.
- Mọi giờ là UTC.

## Thời gian phát hiện

| Sự cố | Gây lúc | Cảnh báo | Bật lúc | Mất |
| --- | --- | --- | --- | --- |
| `ClaimApproved` hỏng, topic `.DLT` không tồn tại | 09:30:17 | `KafkaPartitionStalled` | 09:35:37 | 5 phút 20 giây |
| Kafka chết, hai kỳ phí được phát lúc 09:43:10 | 09:43:10 | `OutboxStuck` (policy-service) | 09:45:36 | 2 phút 25 giây |
| Sự kiện có payload hỏng trong outbox của Payment | 09:47:56 | `OutboxEventFailed` | 09:48:23 | 27 giây |
| DB của Payment chết | 09:48:39 | `BusinessMetricUnreadable` | 09:51:05 | 2 phút 26 giây |
| Payment chết | 09:51:29 | `ServiceDown` | 09:52:51 | 1 phút 22 giây |

Mỗi cảnh báo cộng ba khoảng: ngưỡng (outbox 60 giây), thời gian phải kéo dài (`for`), và tối đa hai chu kỳ 15 giây. Sự cố outbox tuần 10 (177,6 giây) vì vậy sẽ được báo trước khi nó tự hết.

## Tiền có đúng không

- **Kafka chết:** Policy phát hai kỳ quá hạn của H1, chờ trong outbox. Sự kiện đầu được thử gửi 36 lần, sự kiện sau một lần: relay dừng cả lô ở lỗi đầu tiên để giữ thứ tự. Kafka được bật lại lúc 09:46:06, hai sự kiện được gửi lúc 09:46:29, cả hai kỳ đã `PAID` khi kiểm ở 09:47:17. Mỗi kỳ có đúng một payment `SUCCEEDED`; số dư giảm từ 52.632.000 còn 51.632.000, đúng 2 × 500.000.
- **Sau khi DB và Payment khởi động lại:** vẫn hai payment, số dư không đổi.
- **`ClaimApproved` hỏng:** không có lệnh chi nào được tạo.

## Lỗi có sẵn: thiếu topic dead-letter

`kafka-init` tạo `.DLT` cho ba topic nhưng quên `insurbank.claim.approved.v1.DLT`, trong khi Kafka local tắt tự tạo topic. Một message không đọc được trên topic chi bồi thường không có nơi để chuyển tới, nên bị thử lại mãi và **chặn mọi lệnh chi phía sau trong cùng partition**. Test không bắt được vì test tự tạo topic này.

Sửa: vòng lặp trong `kafka-init` tạo `.DLT` cho mọi topic. Sửa lúc 09:36:18, message chuyển sang DLT và partition thông lại lúc 09:36:42, cảnh báo tắt lúc 09:36:51. Không phải khởi động lại Payment.

## Vì sao không dùng số liệu lag của Kafka client

Trong lúc message trên bị thử lại, cùng một thời điểm:

| Nguồn | Giá trị |
| --- | --- |
| Offset đã commit ở broker (kafka-exporter) | còn **1** message ở partition 2 |
| `kafka_consumer_fetch_manager_records_lag` của Payment, partition 2 | **0** |
| `kafka_consumer_fetch_manager_records_lag_max`, cả 6 consumer | **0** |

Test `shouldKeepCommittedOffsetBehindWhileMessageIsBeingRetried` giữ lại điều này.

## Chạy thật tìm ra ba lỗi mà test rule không thấy

1. **`DeadLetterReceived` không bật khi topic vừa được tạo.** Lần đo đầu tiên của topic đã thấy 1 message, và `delta()` lấy mẫu đầu tiên làm gốc nên ra 0. `increase()` trong `OutboxEventFailed` có cùng lỗ: pod mới đánh `FAILED` trước lần đo đầu. Cả hai giờ coi chuỗi chưa có mặt cách đây 1 giờ là bắt đầu từ 0. Sau khi sửa, cảnh báo bật đúng cho chính message đó.
2. **`ServiceDown` của Kafka nhấp nháy.** Khi không còn broker nào, kafka-exporter vẫn trả lời thành công một lần (09:44:56), cảnh báo tắt rồi đếm lại từ đầu trong khi Kafka vẫn chết. Sửa bằng `keep_firing_for: 1m`.
3. **Dashboard "No data" màu xanh.** Ô đếm message DLT hiện chữ xanh khi không có số liệu, trông như mọi thứ ổn. Giờ là màu xám.

Lỗi 1 và 2 đã có ca test `promtool`, đều đỏ trước khi sửa.

## Scrape khi DB chết

Mỗi gauge nghiệp vụ chờ kết nối DB tối đa 3 giây, Payment có ba gauge: một lần đo mất **9,2 giây**. Mức mặc định 10 giây của Prometheus quá sát; với `scrape_timeout: 14s`, lần đo vẫn thành công (`up` giữ bằng 1), nên cảnh báo nói đúng bệnh: DB lỗi, không phải service chết.

## Bộ nhớ

| Container | Đo được | Giới hạn |
| --- | --- | --- |
| Prometheus | 47 MiB | 256 MiB |
| Grafana | 310 đến 364 MiB | 512 MiB (thiết kế dự kiến 256, chạy sát trần ngay khi rảnh) |
| kafka-exporter | 11 đến 35 MiB | 64 MiB |

Grafana mặc định tải thêm hơn 20 plugin không ghim số bản mỗi lần tạo container; đã tắt.

## Chưa chứng minh bằng chạy thật

- **`PaymentReconciliationLate`** chỉ có test `promtool`: muốn thấy thật phải để một payment treo quá 30 phút.
- **Bản sửa `keep_firing_for`** chỉ có test `promtool` cho tình huống nhấp nháy; chưa tắt Kafka lần thứ hai để xem lại.
- Docker Engine tự khởi động lại một lần lúc 09:38:26 giữa hai kịch bản (máy còn khoảng 1,3 GB RAM). Không kịch bản nào trong bảng đang chạy lúc đó, dữ liệu còn nguyên.
- Một lần chạy trên một máy: chưa đo khi có nhiều pod hay lượng message lớn.
