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
| `ClaimApproved` hỏng, topic `.DLT` không tồn tại (rule bản đầu) | 09:30:17 | `KafkaPartitionStalled` | 09:35:37 | 5 phút 20 giây |
| Kafka chết, hai kỳ phí được phát lúc 09:43:10 | 09:43:10 | `OutboxStuck` (policy-service) | 09:45:36 | 2 phút 25 giây |
| Sự kiện có payload hỏng trong outbox của Payment | 09:47:56 | `OutboxEventFailed` | 09:48:23 | 27 giây |
| DB của Payment chết | 09:48:39 | `BusinessMetricUnreadable` | 09:51:05 | 2 phút 26 giây |
| Payment chết | 09:51:29 | `ServiceDown` | 09:52:51 | 1 phút 22 giây |

Mỗi cảnh báo cộng ba khoảng: ngưỡng (outbox 60 giây), thời gian phải kéo dài (`for`), và tối đa hai chu kỳ 15 giây. Sự cố outbox tuần 10 (177,6 giây) vì vậy sẽ được báo trước khi nó tự hết.

## Tiền có đúng không

- **Kafka chết:** Policy phát hai kỳ quá hạn của H1, chờ trong outbox. Sự kiện đầu được thử gửi 36 lần, sự kiện sau một lần: relay dừng lô ngay khi Kafka báo lỗi, để không chờ hết hạn cho từng dòng. Kafka được bật lại lúc 09:46:06, hai sự kiện được gửi lúc 09:46:29, cả hai kỳ đã `PAID` khi kiểm ở 09:47:17. Mỗi kỳ có đúng một payment `SUCCEEDED`; số dư giảm từ 52.632.000 còn 51.632.000, đúng 2 × 500.000.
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

## Chạy thật tìm ra ba lỗi mà test rule ban đầu không thấy

1. **`DeadLetterReceived` không bật khi topic vừa được tạo.** Lần đo đầu tiên của topic đã thấy 1 message, và `delta()` lấy mẫu đầu tiên làm gốc nên ra 0. `increase()` trong `OutboxEventFailed` có cùng lỗ: pod mới đánh `FAILED` trước lần đo đầu. Cả hai giờ coi chuỗi chưa có mặt cách đây 1 giờ là bắt đầu từ 0. Sau khi sửa, cảnh báo bật đúng cho chính message đó.
2. **`ServiceDown` của Kafka nhấp nháy.** Khi không còn broker nào, kafka-exporter vẫn trả lời thành công một lần (09:44:56), cảnh báo tắt rồi đếm lại từ đầu trong khi Kafka vẫn chết. Sửa bằng `keep_firing_for: 1m`.
3. **Dashboard "No data" màu xanh.** Ô đếm message DLT hiện chữ xanh khi không có số liệu, trông như mọi thứ ổn. Giờ là màu xám.

Lỗi 1 và 2 đã có ca test `promtool`, đều đỏ trước khi sửa.

## Review tìm thêm hai trường hợp cảnh báo im lặng hoặc báo sai bệnh

Một lượt review độc lập sau khi đo xong chỉ ra hai lỗi trong chính phần đã "chạy thật thành công". Cả hai đã sửa, có test đỏ trước, và được chạy thật lại lúc 10:27 đến 10:38.

**Partition kẹt trong lúc exporter chập chờn.** Bản đầu của `KafkaPartitionStalled` dùng `for: 5m`. Một lần scrape hỏng làm `for` đếm lại từ đầu, nên exporter hỏng đều 4 phút một lần là cảnh báo không bao giờ bật. Điều kiện 5 phút giờ nằm trong cửa sổ của biểu thức. Chạy lại với một message không có consumer nào nhận:

| Lúc | Việc |
| --- | --- |
| 10:27:31 | Gửi message hỏng, Payment không chạy |
| 10:32:36 | `KafkaPartitionStalled` bật, sau **5 phút 5 giây** |
| 10:32:47 | Làm kafka-exporter đứng hình, một lần scrape hỏng (`up` = 0) |
| 10:33:35 | Cảnh báo vẫn bật ở mọi lần đánh giá |
| 10:34:49 | Payment chạy lại, message sang `.DLT`; cảnh báo tắt lúc 10:34:52 |

**DB treo khác với DB tắt.** DB tắt thì kết nối bị từ chối ngay. DB treo thì kết nối trong pool vẫn mở, HikariCP thử lại từng kết nối tối đa `validation-timeout` (mặc định 5 giây, dài hơn cả `connection-timeout` 3 giây của dự án), nên con số "mỗi gauge chờ tối đa 3 giây" ở thiết kế là sai:

| Payment, ba gauge | Một lần đo | `scrape_timeout` 14 giây |
| --- | --- | --- |
| DB tắt | 9,2 giây | kịp |
| DB treo, trước khi sửa | **15,1 giây** | hết hạn, nên `ServiceDown` sẽ bật và chỉ sai chỗ hỏng |
| DB treo, `validation-timeout: 1000` | 9,2 giây | kịp |

Số 15,1 giây đo trong `MonitoringContractIT`, hai số còn lại đo bằng Prometheus. Chạy lại với DB bị làm đứng hình lúc 10:35:43: `BusinessMetricUnreadable` bật lúc 10:38:06, sau **2 phút 23 giây**; `up` của Payment giữ bằng 1 và `ServiceDown` không bật lần nào.

## Lượt 2: hồ sơ bồi thường, ngân hàng và tiền cần người xử lý

Chạy lúc 13:24 đến 13:38 cùng ngày, sau khi thêm số liệu gọi ngân hàng, circuit breaker và tuổi hồ sơ. Thêm Gateway và Keycloak 26.8.3 cho phần đầu; AI Service cố ý không chạy.

| Sự cố | Gây lúc | Cảnh báo | Bật lúc | Mất |
| --- | --- | --- | --- | --- |
| AI chết, 6 hồ sơ đang chờ OCR | 13:28:29 | `CircuitBreakerRejecting` (`ai-service-ocr`) | 13:29:50 | 1 phút 21 giây |
| Một hồ sơ nộp 31 phút trước vẫn chưa xử lý xong | 13:28:29 | `ClaimSubmissionWaiting` | 13:29:50 | 1 phút 21 giây từ lúc chèn |
| Sự kiện `PaymentSucceeded` thứ hai, khác mã payment, cho kỳ đã trả | 13:34:01 | `PaymentNeedsAttention` (`DOUBLE_PAYMENT_DETECTED`) | 13:34:20 | 19 giây |
| DB của Policy bị làm đứng hình | 13:34:44 | `BusinessMetricUnreadable` (policy-service) | 13:37:05 | 2 phút 21 giây |

Thời điểm bật là lúc công cụ theo dõi nhìn thấy, lệch tối đa khoảng 3 giây.

- **Tiền không đổi vì các sự cố này.** Một kỳ phí đến hạn được thu đúng một lần (`payment_bank_calls_seconds_count{operation="debit", outcome="approved"}` tăng 1), số dư giảm từ 51.632.000 còn 51.132.000. Sau sự kiện trừ hai lần giả, số payment và số dư giữ nguyên: Policy chỉ ghi nhận và báo.
- **AI chết:** 5 hồ sơ đầu gọi tới AI và lỗi, hồ sơ thứ sáu bị từ chối ngay mà không phải chờ. Cảnh báo tắt khoảng 6 phút sau dù AI vẫn chết, vì các hồ sơ đã hẹn lại 10 phút một lần nên không còn lời gọi nào bị từ chối trong 5 phút. Lúc đó `ClaimSubmissionWaiting` là dấu hiệu còn lại.
- **DB treo:** mỗi lần đo Policy mất 6,2 đến 6,3 giây (hai gauge, mỗi gauge chờ khoảng 3 giây), `up` giữ bằng 1, `ServiceDown` không bật. `ClaimSubmissionWaiting` tắt trong lúc đó vì gauge là `NaN`, đúng như `BusinessMetricUnreadable` cảnh báo.
- **Gateway:** `/actuator/health`, `/info` và `/prometheus` trả 404 ở cổng 8080 và 200 ở cổng 8084; `/actuator/env` không phục vụ ở cả hai (302 về trang đăng nhập); `/api/v1/claims` ở 8084 trả 401.
- **Dashboard:** thêm ô mới làm ô *Dead-letter messages* hẹp lại, tên topic nhỏ tới mức không đọc được. Chỉ thấy khi mở thật; đã rút gọn nhãn.

Phá thử rule: 13 lần sửa sai rule, mỗi lần đều làm ít nhất một test đỏ. Lượt đầu có một lần không đỏ (so tuổi tiến trình mà không phân biệt pod), nên đã thêm ca "thêm pod mới thì việc cũ của pod đang chạy không báo lại".

## Bộ nhớ

| Container | Đo được | Giới hạn |
| --- | --- | --- |
| Prometheus | 47 MiB | 256 MiB |
| Grafana | 310 đến 364 MiB | 512 MiB (thiết kế dự kiến 256, chạy sát trần ngay khi rảnh) |
| kafka-exporter | 11 đến 35 MiB | 64 MiB |

Grafana mặc định tải thêm hơn 20 plugin không ghim số bản mỗi lần tạo container; đã tắt.

## Chưa chứng minh bằng chạy thật

- **`PaymentReconciliationLate`** chỉ có test `promtool`: muốn thấy thật phải để một payment treo quá 30 phút.
- **Counter từ 1 về đúng 1 khi service khởi động lại** (`PaymentNeedsAttention`, `OutboxEventFailed`) chỉ có test `promtool`.
- **Hồ sơ chuyển `FAILED` ở phút 43** chỉ có test `promtool` cho rule và test đơn vị cho số lần thử; lượt 2 dừng trước đó.
- **Lời gọi ngân hàng `unknown`, `error` và breaker thẩm định** không được gây thật ở lượt này; có test đơn vị.
- **Bản sửa `keep_firing_for`** chỉ có test `promtool` cho tình huống nhấp nháy; chưa tắt Kafka lần thứ hai để xem lại.
- **`DeadLetterReceived` khi topic bị xóa rồi tạo lại, hoặc khi exporter đổi `instance`** chỉ có test `promtool`.
- Docker Engine tự khởi động lại một lần lúc 09:38:26 giữa hai kịch bản (máy còn khoảng 1,3 GB RAM). Không kịch bản nào trong bảng đang chạy lúc đó, dữ liệu còn nguyên.
- Một lần chạy trên một máy: chưa đo khi có nhiều pod hay lượng message lớn.
