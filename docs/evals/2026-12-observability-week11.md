# Gây sự cố thật để đo thời gian phát hiện (tuần 11, 24/12/2026)

> Dữ liệu giả lập, một lần chạy, một máy. Báo cáo trả lời một câu: khi dòng tiền hỏng, cảnh báo có bật không và sau bao lâu. Thời gian lệch vài giây giữa các lần chạy là bình thường.

Theo [thiết kế giám sát](../plans/2026-12-24-observability-week11-design.md), mục 5. Quyết định: [ADR-0018](../adr/0018-tested-alert-rules-and-committed-lag.md). Cách xử lý từng cảnh báo: [runbook](../runbook-alerts.md).

## Điều kiện chạy

- Policy và Payment (profile `local`) chạy bằng jar trên máy host; Kafka, Schema Registry, Redis, hai PostgreSQL, Prometheus 3.13.7, Grafana 13.4.1 và kafka-exporter 1.12.0 trong Docker. Lượt 1 không chạy Gateway, AI Service, Ollama.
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

## Lượt 3: AI Service

Chạy lúc 01:27 đến 01:51 ngày 25/12/2026. AI Service chạy trên máy host, nghe `127.0.0.1:8083`; model `qwen3-vl:4b-instruct` trên Ollama, chỉ có CPU; ảnh golden H1 mang nhãn `SYNTHETIC`. Khóa Gemini luôn để trống nên không có gì được gửi ra ngoài. Token do một bộ phát JWT giả ở máy cấp, vì máy không đủ RAM để chạy thêm Keycloak.

Tham số khác mặc định, vì CPU quá chậm so với trần mặc định: `OLLAMA_TIMEOUT_SECONDS=1200` (mặc định 120) và `CLAIM_AUDIT_TIMEOUT_SECONDS=1200` (mặc định 90; riêng ca trần 5 giây đặt là 5). Lượt nộp qua Policy còn nâng `assess-timeout` lên 960 giây và `lease` lên 20 phút.

| Tình huống | Số liệu ghi được | Kết quả với hồ sơ |
| --- | --- | --- |
| Đọc một hóa đơn | `vision/ollama/ok` = 1, 524,5 giây, 3.501 token vào, 725 token ra | Job xong sau 525,2 giây tính từ lúc nộp (theo DB), lệch 0,7 giây |
| Thẩm định đủ thời gian | `chat/ollama/ok` = 1, 100,6 giây, 1.925 token vào, 273 token ra | `APPROVE` 21.838.000, đúng đáp án ca H1 |
| Thẩm định với trần 5 giây | `chat/ollama/cancelled` = 1, đúng 5,0 giây | Trả lời sau 6,0 giây: `MANUAL_REVIEW`, lý do `AUDIT_UNAVAILABLE` |
| Cấu hình Gemini mà không có khóa | `ai_llm_fallbacks_total{reason="GEMINI_UNAVAILABLE"}` = 1 cho mỗi loại việc | Ollama làm thay |
| Ollama không trả lời (trỏ vào cổng không có ai nghe) | `vision/ollama/unavailable` = 1 | Job về `PENDING`, hẹn thử lại sau 30 giây |
| AI Service chết lúc 01:32:05 | `ServiceDown` (`ai-service`) bật lúc 01:33:21, sau **1 phút 16 giây** | |

- **Trần mặc định 90 giây cắt đúng lời gọi này.** Lần thẩm định đủ thời gian mất 100,6 giây. Với cấu hình mặc định trên máy chỉ có CPU, nó sẽ được đếm là `cancelled` chứ không biến mất.
- **Máy đầy tải:** trong gần 9 phút Ollama đọc ảnh, một lần đo `/metrics` mất nhiều nhất 0,95 giây (trần 14 giây), `up` giữ bằng 1 và `ServiceDown` không bật.
- **Nghe ở `127.0.0.1` vẫn đo được** với Docker Desktop trên Windows. Docker trên Linux thì phải thêm `--host 0.0.0.0`; trường hợp này chưa chạy thử.
- **Qua Policy thật:** nộp ca H1 vào Policy lúc 01:48:43, Policy gọi AI Service, model local thẩm định, hồ sơ sang `AWAITING_REVIEW` lúc 01:49:47. Nó không được tự duyệt vì Payment không chạy nên thiếu dữ liệu ngân hàng, đúng thiết kế. Ảnh đã đọc trước đó nên bước OCR dùng lại kết quả cũ.
- **Lỗ hổng tìm ra khi review: mọi model chết mà không cảnh báo nào bật.** Với OCR, AI Service thử 3 lần trong khoảng 3 phút rồi bỏ cuộc, hồ sơ thành `FAILED`. Lúc đó hồ sơ chưa chờ đủ 30 phút, và breaker không mở vì AI Service vẫn trả lời. Suy ra từ code và test sẵn có, chưa gây lại bằng chạy thật. Runbook đã ghi cách nhận ra trên dashboard; lúc đo chưa có cảnh báo riêng cho hồ sơ `FAILED`. Sau đó đã thêm `ClaimSubmissionFailed`, xem Lượt 4.
- **Dashboard:** ở bản đầu, ô *Model calls by result* vẽ đường riêng cho từng kết quả, và `cancelled` = 1 nằm khuất dưới ba đường khác cũng bằng 1. Test không thấy được lỗi này. Ô đó và ô *Switched to the local model* giờ vẽ chồng lên nhau.

Test tích hợp bắt được một lỗi của chính PR này: một test thay hàm dựng bộ thẩm định bằng hàm giả thiếu tham số số liệu mới. Bộ test mặc định và mypy đều không thấy, vì hàm giả được gắn lúc chạy.

## Lượt 4: hồ sơ hỏng vì hệ thống

Chạy lúc 02:27 đến 02:35 ngày 25/12/2026, để gây lại lỗ hổng tìm ra ở Lượt 3 sau khi thêm `ClaimSubmissionFailed`. Policy (jar), AI Service, PostgreSQL và Prometheus 3.13.7 với đúng file rule trong repo đều chạy thật. Bộ phát token và Ollama là giả; khóa Gemini để trống. Kafka, Payment, Gateway không chạy nên `ServiceDown` của chúng bật suốt lượt này.

| Tình huống | Hồ sơ | Cảnh báo |
| --- | --- | --- |
| Model trả lời nhưng không ra hóa đơn (như ảnh mờ) | Nộp 02:27:11, `FAILED` / `OCR_EXTRACTION_UNPARSEABLE` lúc 02:27:17 | Không cảnh báo hồ sơ nào bật trong 74 giây theo dõi; `FAILED_UNREADABLE` = 1 |
| Tắt Ollama, AI Service vẫn sống | Nộp 02:28:57, AI Service gọi model 3 lần, `FAILED` / `OCR_EXTRACTORS_UNAVAILABLE` lúc 02:31:37 | `ClaimSubmissionFailed` bật lúc 02:32:05: **28 giây** sau khi hồ sơ hỏng, 3 phút 8 giây sau khi nộp |
| Khởi động lại Policy lúc cảnh báo đang bật, counter về 0 | Không đổi | Vẫn bật |
| Tắt AI Service khi hồ sơ đang chờ, khoảng chờ rút còn 2 giây (mặc định cộng lại khoảng 43 phút) | `FAILED` / `AI_UNAVAILABLE` sau đúng 8 lần thử | `FAILED_SYSTEM` tăng từ 0 lên 1. Cảnh báo đã bật sẵn từ tình huống trước nên không đo được lúc bật |

- **Lỗ hổng ở Lượt 3 là thật.** Khi mọi model chết, `ClaimSubmissionWaiting` và `CircuitBreakerRejecting` không bật lần nào; `ClaimSubmissionFailed` là cảnh báo hồ sơ duy nhất.
- **Phá thử rule:** 11 bản sửa sai, bản nào cũng làm test đỏ. Lần phá đầu có một bản lọt (rút cửa sổ 1 giờ còn 5 phút), nên đã thêm ca "50 phút sau vẫn còn báo".

## Bộ nhớ

| Container | Đo được | Giới hạn |
| --- | --- | --- |
| Prometheus | 47 MiB | 256 MiB |
| Grafana | 310 đến 364 MiB | 512 MiB (thiết kế dự kiến 256, chạy sát trần ngay khi rảnh) |
| kafka-exporter | 11 đến 35 MiB | 64 MiB |

Grafana mặc định tải thêm hơn 20 plugin không ghim số bản mỗi lần tạo container; đã tắt.

## Chưa chứng minh bằng chạy thật

- **Gemini với khóa thật:** số token và lý do `GEMINI_RATE_LIMITED`, `GEMINI_AUTH`, `GEMINI_BLOCKED` chỉ có test đơn vị theo dạng phản hồi trong tài liệu.
- **`PaymentReconciliationLate`** chỉ có test `promtool`: muốn thấy thật phải để một payment treo quá 30 phút.
- **Counter từ 1 về đúng 1 khi service khởi động lại** (`PaymentNeedsAttention`, `OutboxEventFailed`, `ClaimSubmissionFailed`) chỉ có test `promtool`.
- **Hồ sơ chuyển `FAILED` ở phút 43**, lúc `ClaimSubmissionWaiting` tắt và `ClaimSubmissionFailed` bật, chỉ có test `promtool`; lượt 2 dừng trước đó. Lượt 4 thấy đủ 8 lần thử nhưng với khoảng chờ rút ngắn.
- **Lời gọi ngân hàng `unknown`, `error` và breaker thẩm định** không được gây thật ở lượt này; có test đơn vị.
- **Bản sửa `keep_firing_for`** chỉ có test `promtool` cho tình huống nhấp nháy; chưa tắt Kafka lần thứ hai để xem lại.
- **`DeadLetterReceived` khi topic bị xóa rồi tạo lại, hoặc khi exporter đổi `instance`** chỉ có test `promtool`.
- Docker Engine tự khởi động lại một lần lúc 09:38:26 giữa hai kịch bản (máy còn khoảng 1,3 GB RAM). Không kịch bản nào trong bảng đang chạy lúc đó, dữ liệu còn nguyên.
- Một lần chạy trên một máy: chưa đo khi có nhiều pod hay lượng message lớn.
