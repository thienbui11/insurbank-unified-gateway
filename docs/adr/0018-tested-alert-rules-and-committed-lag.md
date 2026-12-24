# ADR-0018: Cảnh báo là rule có test trong repo, lag đo từ offset đã commit

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-24
- **Người quyết định:** Thien

## Bối cảnh

ADR-0005, 0011 và 0012 đều kết thúc bằng một câu kiểu "cần cảnh báo khi...", nhưng chưa có gì đọc các số liệu đó. Ở lượt demo tuần 10, một `ClaimApproved` nằm trong outbox 177,6 giây và chỉ được phát hiện vì có người ngồi nhìn ([báo cáo](../evals/2026-12-claim-demo-week10.md)).

Hai điểm khiến việc này khó hơn "cắm Prometheus vào":

- Rule sai thì **im lặng**, không báo lỗi. Đổi tên một số liệu trong Java là cảnh báo tắt vĩnh viễn mà CI vẫn xanh.
- ADR-0011 cố ý thử lại vô hạn lỗi tạm thời, nên một message có thể làm đứng cả partition. Số liệu lag của Kafka client không thấy tình huống này: client tăng vị trí đọc ngay khi trả message cho ứng dụng, rồi mới tính lag. Đo thật: message đang bị thử lại, client báo lag 0, broker báo còn 1 ([báo cáo tuần 11](../evals/2026-12-observability-week11.md)).

## Quyết định

1. **Cảnh báo là file rule Prometheus trong repo**, có test bằng `promtool test rules` chạy trong CI. Bộ test có cả số liệu của sự cố thật tuần 10.
2. **Tên số liệu là hợp đồng.** `MonitoringContractIT` ở mỗi service đọc rule và dashboard, rồi kiểm từng tên và từng giá trị nhãn mà rule lọc theo (`result="failed"`) có thật ở `/actuator/prometheus`.
3. **Lag đo từ offset đã commit ở broker**, bằng kafka-exporter. Cảnh báo dựa trên "còn lag **và** offset không tiến", không dựa trên lag lớn hay nhỏ: lag lớn mà vẫn tiến là hệ thống đang bận, không phải đang hỏng. Điều kiện 5 phút nằm trong cửa sổ của biểu thức, không dùng `for`: một lần scrape hỏng làm `for` đếm lại từ đầu, exporter chập chờn thì cảnh báo không bao giờ bật.
4. **Consumer commit offset đầu tiên ngay khi được giao partition** (`AssignmentCommitOption.ALWAYS`). kafka-exporter bỏ qua topic mà group chưa commit lần nào, nên nếu không làm vậy, message đầu tiên của một topic mà bị kẹt sẽ vô hình.
5. **Có cảnh báo cho việc không đo được** (`BusinessMetricUnreadable`). Gauge đọc DB trả `NaN` khi DB lỗi, và mọi phép so sánh với `NaN` đều sai, nên các cảnh báo khác im đúng lúc DB chết. Cùng cảnh báo này bật khi kafka-exporter trả lời mà không có số liệu lag. Để lần scrape kịp xong khi DB treo, `validation-timeout` của pool đặt 1 giây: mặc định 5 giây dài hơn cả `connection-timeout` 3 giây.
6. **"Có việc mới xảy ra" được so với giá trị cách đây 1 giờ, chưa có thì coi là 0.** `increase()` và `delta()` lấy mẫu đầu tiên làm gốc, nên một chuỗi số liệu vừa xuất hiện đã bằng 1 (topic `.DLT` vừa tạo, pod vừa khởi động) sẽ không bật cảnh báo. Lỗi này chỉ lộ ra khi chạy thật.
7. **Chưa có Alertmanager.** Không có kênh trực nào để gửi tới trong một dự án demo; rule dùng nguyên khi thêm sau.

## Hệ quả

- Tích cực: đổi tên số liệu, sửa ngưỡng hay xóa rule đều làm CI đỏ. Consumer chết vẫn còn số liệu lag vì số liệu nằm ở broker. File rule mang nguyên sang Kubernetes được.
- Tiêu cực / chi phí:
  - Không ai được báo chủ động. Vì vậy `OutboxEventFailed` và `DeadLetterReceived` giữ trạng thái bật 1 giờ, để người mở dashboard muộn vẫn thấy.
  - Hai cảnh báo đó tự tắt sau 1 giờ dù chưa ai xử lý. Runbook chỉ ra câu SQL và ô dashboard để kiểm lại.
  - Topic `.DLT` đã có message cũ mà Prometheus chạy lần đầu, hoặc mất số liệu hơn 1 giờ, thì `DeadLetterReceived` bật lại trong 1 giờ. Chấp nhận: báo thừa một lần còn hơn bỏ sót một lệnh tiền.
  - `OutboxEventFailed` còn hai khe hở khi cùng một `instance` khởi động lại: counter `failed` trước và sau đều bằng 1 thì Prometheus không phân biệt được; service chết từ 1 đến 2 giờ rồi đánh `FAILED` ngay trước lần đo đầu thì báo trễ tới 1 giờ. Trên Kubernetes không gặp vì pod mới có `instance` mới.
  - Thêm ba container, bật riêng bằng profile `observability`.
  - `MonitoringFiles` có hai bản giống nhau ở Payment và Policy, vì hai service không chia sẻ code (ADR-0001).
- Việc phải làm kèm theo: số liệu gọi ngân hàng, circuit breaker và AI Service cùng ba cảnh báo còn lại (PR 2, PR 3 của tuần 11); Alertmanager khi có kênh nhận thật.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Cảnh báo soạn trong Grafana | Không tìm thấy cách kiểm rule ngoại tuyến trong tài liệu, nên không test được trong CI |
| Bộ OpenTelemetry đầy đủ (Collector, Tempo, Loki) | Thêm trace và log nhưng không giúp phát hiện thêm sự cố nào ở trên; quá nặng để chạy cùng Ollama trên một laptop |
| `records-lag` của Kafka client | Báo 0 khi message đang bị thử lại; mất hẳn khi consumer chết |
| Cảnh báo khi lag vượt một ngưỡng | Thu phí đầu ngày tạo lag lớn là bình thường; một message kẹt chỉ có lag 1 |
| Tự đếm message kẹt trong error handler Java | Thêm code vào đường đi của tiền để đo thứ broker đã biết |

## Câu trả lời phỏng vấn (1-2 câu)

> Client tính lag theo vị trí đã đọc, không phải đã commit, nên một message bị thử lại mãi vẫn cho lag bằng 0; tôi đo từ offset đã commit ở broker và cảnh báo khi còn lag mà offset không tiến. Rule có unit test dùng lại số liệu của sự cố thật, và CI đỏ nếu rule trỏ tới một số liệu không còn tồn tại.
