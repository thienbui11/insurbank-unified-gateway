# Lần vết một giao dịch qua mọi service

- **Ngày:** 01/01/2027
- **Trạng thái:** Thien chọn hướng A và duyệt bản thiết kế này ngày 01/01/2027. Kế hoạch: [2027-01-01-end-to-end-tracing-plan.md](2027-01-01-end-to-end-tracing-plan.md).
- **Service:** Policy, Payment, Gateway, AI Service. Hai cột mới (Policy `V10`, AI `0005`), không đổi hợp đồng sự kiện hay OpenAPI.
- **ADR:** viết mới ADR-0025. ADR-0018 từng loại bộ OpenTelemetry đầy đủ vì nó không giúp *phát hiện* thêm sự cố; việc này trả lời câu hỏi khác: đã biết có chuyện, thì chuyện nằm ở đâu.

## 1. Vấn đề

Ngày 31/12/2026, hồ sơ H5 mất 12 phút 22 giây từ lúc nộp tới lúc chờ duyệt. Để biết thời gian đi đâu, tôi phải mở bốn file log và ghép giờ bằng tay:

| Đoạn | Thời gian |
| --- | --- |
| AI đọc ảnh | 9 phút 50 giây |
| Policy xin token lỗi, hẹn lại | 30 giây |
| AI thẩm định | 1 phút 57 giây |
| Duyệt tới lúc tiền vào tài khoản | 1,6 giây |

Policy và Payment đã có thư viện lần vết và lấy mẫu 100%, nhưng vô dụng vì ba lý do:

1. **Không gửi đi đâu.** Không có exporter.
2. **Vết đứt ở mọi chỗ chuyển việc qua DB.** Outbox, `claim_submission`, `ocr_job` đều do một job khác nhặt lên sau, trong một luồng không biết ai đã giao việc. Dòng log "Chi bồi thường xong" của Payment có ô mã vết trống.
3. **`correlation_id` có mà không thấy.** Nó nằm trong MDC và header Kafka, nhưng không mẫu log nào in ra. `docs/architecture.md` mục 9 đang ghi sai chỗ này.

**Xong nghĩa là:** gõ mã hồ sơ vào Jaeger, thấy từng đoạn ở bảng trên mà không mở log. Một kỳ phí cũng vậy, từ lúc Policy phát `PremiumDue` tới lúc ngân hàng trả lời và Policy ghi kết quả.

## 2. Các hướng đã cân nhắc

| Hướng | Đánh đổi | |
| --- | --- | --- |
| **A. Lưu mã vết cạnh việc được giao** (outbox, hồ sơ, job đọc ảnh), gồm cả phần sửa log của C | Hai cột mới, phải sửa từng chỗ chuyển việc | **Chọn** |
| B. Java agent của OpenTelemetry | Gần như không sửa code, nhưng agent không biết ba bảng trên là hàng đợi: vết vẫn đứt đúng ở chỗ cần nhất. Thêm một file chạy trong mọi pod | Loại |
| C. Chỉ in `correlation_id` ra log | Rẻ nhất. Vẫn phải ghép giờ bằng tay | Gộp vào A |

## 3. Nguyên tắc

1. **Lần vết không bao giờ làm hỏng giao dịch.** Jaeger chết, mã vết lưu trong DB bị hỏng, hay thư viện lần vết ném lỗi: tiền vẫn đi đúng, chỉ mất vết.
2. **Chỉ ghi việc có ý nghĩa.** Các job quét khoảng 5 lần mỗi giây, tức hơn 400.000 lượt rỗng mỗi ngày. Không lượt nào được lên Jaeger.
3. **Không có dữ liệu khách hàng trong vết.** Dùng danh sách thẻ cho phép, không dùng danh sách cấm.
4. **Mặc định tắt.** Không khai địa chỉ nơi nhận thì không gửi gì.

## 4. Không làm

- OpenTelemetry Collector, Tempo, Loki, Elasticsearch. Jaeger một container, lưu trong bộ nhớ, khởi động lại là mất.
- Gom log tập trung. Log vẫn ở từng service, nhưng có mã để tìm.
- Cảnh báo dựa trên vết. Cảnh báo vẫn dùng số liệu Prometheus (ADR-0018).
- Bật trên Kubernetes và trong smoke test. Không biến môi trường nào thành bắt buộc.
- Lần vết trong trình duyệt.

## 5. Hình dạng của vết

Số trong hình là số thật của H5, ghép từ log. Hình là bản phác thứ Jaeger sẽ cho thấy.

```
Vết 1: nộp hồ sơ                                          correlation_id = CLM-2026-…
  api-gateway     POST /v1/claims                         ▏
  policy          POST /v1/claims                         ▏
  ai              POST /v1/ocr/invoices                   ▏  lưu mã vết vào ocr_job
  ai              ocr.process (lần 1)                     ████████████████████  9:50
  ai                └ llm.vision  ollama                  ███████████████████
  policy          claim.process   RETRY_SCHEDULED                             ▏ lỗi token, hẹn 30 giây
  policy          claim.process   AWAITING_REVIEW                               ████  1:57
  ai                └ POST /v1/claims/assess › llm.chat                         ████

Vết 2: duyệt hồ sơ                                        correlation_id = CLM-2026-…  (cùng mã)
  api-gateway     POST /v1/claims/{claimId}/review        ██
  policy            └ outbox ClaimApproved                  ████     từ lúc ghi outbox tới lúc Kafka nhận
  payment               └ claim.approved receive                ████
  payment                   └ bank.credit  approved               ██

Vết 3: một kỳ phí                                         correlation_id = eventId của PremiumDue
  policy          PremiumDue
  policy            └ outbox PremiumDue
  payment               └ premium.due receive › bank.debit approved
  payment                   └ outbox PaymentSucceeded
  policy                        └ payment.result receive
```

**Vì sao hồ sơ có hai vết.** Người duyệt có thể mở hồ sơ sau ba ngày. Một vết dài ba ngày thì mọi thanh khác co lại thành vạch. Hai vết nối với nhau bằng mã hồ sơ: tìm `correlation_id=CLM-…` ở `policy-service` thì ra cả hai. Tôi không dùng span link của OpenTelemetry: nó cho thêm một đường bấm trong Jaeger, đổi lại `ReviewClaimService` phải biết về lần vết. Hồ sơ được duyệt tự động không chờ người nên chỉ có một vết.

Tên topic và tên span ở trên là minh họa; tên chính xác chốt ở kế hoạch.

## 6. Vết bắt đầu ở đâu

Chỉ hai nơi được mở một vết mới:

| Nơi | Khi nào |
| --- | --- |
| Gateway | Request ghi (`POST`, `PUT`, `PATCH`, `DELETE`) |
| Outbox của Policy, Payment | Ghi sự kiện mà không có vết nào đang được ghi: job phát `PremiumDue`, job đối soát chốt được một khoản |

Ở Policy và Payment, bộ lấy mẫu riêng thay cho tỷ lệ 100% hiện tại: có cha thì theo cha; không có cha thì chỉ lấy khi span thuộc loại `PRODUCER`. Nhờ vậy lượt quét rỗng, `/actuator`, Prometheus đều tự rơi ra ngoài mà không phải liệt kê từng cái. AI Service không bao giờ tự mở vết.

**Gateway là ranh giới tin cậy.** Nó bỏ `traceparent`, `tracestate`, `baggage`, `b3` và `X-B3-*` do bên ngoài gửi vào, trước khi bất kỳ bộ đo nào đọc. Nếu không, người ngoài chọn được mã vết của mình, hoặc gắn request của mình vào vết của người khác.

**Request đọc không lên Jaeger.** Trang hồ sơ hỏi trạng thái 99 lần cho một mình H5. Gateway gắn cho chúng một mã vết với cờ "không lấy mẫu", nên cả chuỗi phía sau không gửi vết, nhưng log vẫn có mã để tìm.

## 7. Từng chỗ nối

| Chỗ nối | Hiện tại | Sau khi sửa |
| --- | --- | --- |
| Gateway → Policy, Payment | Không có thư viện lần vết | Thêm bridge, exporter; bật truyền ngữ cảnh cho Reactor |
| Policy → AI, Payment (HTTP) | `RestClient.builder()` tĩnh nên không truyền gì | Gắn `ObservationRegistry` cho client nộp ảnh, thẩm định và client Payment. Client hỏi trạng thái OCR để nguyên, không đo |
| Ghi outbox | `headers` chỉ có `correlation_id` | Thêm `traceparent`. Cột đã có từ V3, đúng với ghi chú ban đầu |
| `OutboxRelay` → Kafka | Chép nguyên header | Tạo span bắt đầu từ `created_at`, kết thúc khi Kafka xác nhận; gửi `traceparent` của span này thay cho giá trị đã lưu |
| Kafka → consumer | Listener không đọc `traceparent` | `spring.kafka.listener.observation-enabled: true`. Không thêm `ContainerCustomizer` |
| Payment → ngân hàng | Chỉ có timer | `MeteredCoreBank` ghi thêm một span sau khi có kết quả |
| Nộp hồ sơ → job xử lý | Không lưu | Cột `claim_submission.traceparent` |
| Nộp ảnh → worker đọc ảnh | Không lưu | Cột `ocr_job.traceparent`, `ocr_job.correlation_id` |
| AI → model | Chỉ có số liệu | Lớp đo sẵn có (`metered.py`) ghi thêm một span |

Bốn chi tiết dễ làm sai:

- **Span của relay đo thời gian nằm chờ trong outbox**, không chỉ lúc gửi. Ở lượt demo tuần 10 có sự kiện nằm đó 177,6 giây, chỉ phát hiện được vì có người ngồi nhìn (ADR-0018). Lần gửi lỗi không xuất span; lần thành công mang thẻ số lần thử.
- **Span ngân hàng và model ghi sau khi lời gọi đã xong**, trong đúng khối đang nuốt lỗi của việc đo. Việc ghi vết không thể đổi kết quả trừ tiền: `BankDebitStep` coi mọi exception là `UNKNOWN`.
- **Lượt hỏi OCR mà ảnh chưa đọc xong không xuất span.** Lượt có kết quả hoặc có lỗi thì xuất, kèm kết quả (`AWAITING_REVIEW`, `RETRY_SCHEDULED`…).
- **Nộp lại đúng ảnh cũ** thì AI trả job đang có, và job đó thuộc vết của lần nộp đầu. Cả hai phía gắn thẻ `ocr.job_id` để lần sang được.

### Trong Clean Architecture

- `domain` không đổi.
- Mã vết của hồ sơ do adapter JDBC tự ghi lúc `INSERT` và trả kèm trong `Leased`. `ClaimSubmission` không biết gì về nó.
- Application chỉ thêm một port nhỏ: chạy một việc nền trong vết đã lưu, và cho biết kết quả có đáng giữ không. Hiện thực nằm ở `infrastructure.tracing`.
- Policy, Payment, Gateway mỗi service giữ bản riêng của phần này, như `OutboxRelay` hiện nay.

## 8. Migration

| DB | Version | Nội dung |
| --- | --- | --- |
| Policy | `V10` | `claim_submission.traceparent VARCHAR(55)`, cho phép `NULL` |
| AI | `0005` | `ocr_job.traceparent VARCHAR(55)`, `ocr_job.correlation_id VARCHAR(64)`, cho phép `NULL` |

- Bản code trước chạy được với schema mới, vì cả ba cột cho phép `NULL` (ADR-0021). Dòng cũ không có mã vết thì được xử lý như hôm nay.
- **Không đặt `CHECK` định dạng**, khác thói quen của dự án, và có chủ ý: một mã vết lạ không được làm hỏng lệnh nộp hồ sơ. Giá trị ghi vào do code tạo từ span hiện tại nên luôn đúng 55 ký tự. Lúc đọc ra thì kiểm định dạng, sai thì bỏ qua.

## 9. Log

- Ba service Java in cả hai mã trong mỗi dòng: `[trace=… span=… corr=CLM-2026-…]`, qua `logging.pattern.correlation`.
- AI Service thêm `trace_id`, `span_id` vào JSON. Worker đọc ảnh log kèm `correlation_id` của hồ sơ; hiện nó không có mã nào.
- `SubmitClaimService` sinh mã hồ sơ **trước** khi gửi ảnh, để AI nhận đúng mã ngay từ request đầu. Hiện AI phải tự sinh một mã ngẫu nhiên.
- Duyệt hồ sơ, chi lại và đối soát lệnh chi cũng đặt `correlation_id` bằng mã hồ sơ. Sự kiện `ClaimApproved` từ người duyệt vì vậy mang mã hồ sơ thay cho `eventId`.

Để tìm được theo mã, span nào tạo ra lúc MDC đã có `correlation_id` thì mang mã đó làm thẻ. Consumer Kafka và endpoint duyệt gắn thêm cho span bao ngoài, nên hồ sơ bị từ chối (không có sự kiện nào) vẫn tìm ra.

Hai mã có vai trò khác nhau: **mã vết** cho biết một lần chạy tốn thời gian ở đâu; **`correlation_id`** là mã nghiệp vụ, sống qua nhiều vết và còn nguyên khi lần vết tắt.

## 10. Dữ liệu được phép vào vết

Kiểm thư viện thấy ba chỗ sẽ làm lộ dữ liệu nếu chỉ bật lên rồi dùng:

- URL Policy gọi Payment chứa `debit_account_ref`: `/v1/accounts/{accountRef}/behavior-features`. Micrometer ghi URL đầy đủ vào thẻ `http.url`.
- Bridge OpenTelemetry chép nguyên thông điệp lỗi và stack trace vào span. Thông điệp có thể chứa tham số SQL hay nội dung hóa đơn.
- Gateway ghi URI đầy đủ.

Vì vậy mọi span đi qua một bộ lọc ngay trước khi gửi, thay ở bean `SpanExporters` của Spring Boot:

- Chỉ giữ thẻ có trong danh sách: phương thức, URI dạng mẫu, mã trạng thái, topic, consumer group, partition, offset, loại sự kiện, kết quả, số lần thử, tên model, số token, `correlation_id`, `ocr.job_id`, mã kỳ phí.
- Lỗi chỉ còn tên loại exception.

Thẻ mới mà quên khai thì mất thẻ, không lộ dữ liệu. AI Service tự tạo từng span nên chỉ ghi đúng các thẻ trên, và tắt việc tự ghi exception.

Mã hồ sơ, mã kỳ phí là định danh nội bộ, đã có trong log. Chúng vẫn bị cấm làm nhãn số liệu, vì lý do khác (số chuỗi tăng vô hạn).

## 11. Nơi nhận vết

- Jaeger `jaegertracing/jaeger:2.23.0`, trong profile `observability`, giới hạn bộ nhớ và số vết giữ lại. Giao diện cổng 16686, nhận vết cổng 4318, chỉ mở ở `127.0.0.1`.
- Java bật bằng `MANAGEMENT_OTLP_TRACING_ENDPOINT`, Python bằng `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`. Cả hai là biến chuẩn của thư viện. Không khai trong `application.yml`, kể cả giá trị rỗng, vì Spring Boot bật exporter khi thuộc tính tồn tại.
- Gửi theo lô ở luồng riêng. Hàng đợi đầy thì bỏ span, không chặn giao dịch. Đặt timeout ngắn để Jaeger chết không kéo dài lúc tắt pod.

**Phải tải thêm** (tôi hỏi riêng trước khi tải):

| Thứ | Nguồn | Dung lượng |
| --- | --- | --- |
| Image Jaeger 2.23.0 | Docker Hub | 56,7 MB (nén) |
| `opentelemetry-exporter-otlp` 1.69.1, dùng bộ gửi của JDK | Maven Central | khoảng 0,5 MB |
| `opentelemetry-sdk`, `opentelemetry-exporter-otlp-proto-http` và gói đi kèm | PyPI | khoảng 1 MB |

Mặc định exporter Java kéo theo OkHttp và thư viện Kotlin. Thay bằng bộ gửi của JDK thì bớt ba thư viện phải theo dõi lỗ hổng (ADR-0024). Nếu Spring Boot không nhận bộ gửi này thì dùng OkHttp và ghi lại lý do.

## 12. Kiểm chứng

| Điều phải đúng | Cách chứng minh |
| --- | --- |
| Lần vết hỏng không hỏng tiền | Unit test với `Tracer` ném lỗi ở mọi hàm: outbox vẫn ghi, relay vẫn gửi, kết quả ngân hàng giữ nguyên |
| Nơi nhận chết không ảnh hưởng | IT: endpoint trỏ vào cổng đóng, 50 luồng cùng trừ một kỳ phí → đúng một payment `SUCCEEDED`, ứng dụng tắt đúng hạn |
| Mã vết hỏng trong DB | IT: `headers` và `claim_submission.traceparent` chứa rác hoặc `NULL` → vẫn gửi, vẫn xử lý |
| Kỳ phí là một vết | E2E: đọc API của Jaeger, một mã vết có span của cả Policy và Payment, đủ từ `PremiumDue` tới kết quả |
| Duyệt tới tiền là một vết | E2E: test đóng vai Gateway, gửi `traceparent`, tìm lại ở span `bank.credit` |
| Vết nối qua job hồ sơ và qua AI | E2E: stub AI nhận đúng mã vết khi thẩm định. AI: test worker nối vào mã đã lưu trong `ocr_job` |
| Không lộ dữ liệu | Test bộ lọc với span chứa URL có mã tài khoản và exception có thông điệp; E2E quét toàn bộ JSON của Jaeger, không được thấy `debit_account_ref`, `customer_ref` |
| Không có rác | E2E: để hệ thống chạy không 30 giây, Jaeger không nhận thêm vết nào |
| Gateway không tin mã bên ngoài | `GatewayBffIT`: gửi `traceparent` tự chế, Policy nhận mã khác. `GET` ra cờ không lấy mẫu. Cổng quản trị không sinh vết |
| Cả luồng thật | Chạy bốn service với AI thật, so từng đoạn trong Jaeger với giờ trong log, chụp ảnh cho README |

Chạy thêm `make e2e`, `make observability-test`, `make security-scan`. Các rule cảnh báo không dùng số liệu nào bị ảnh hưởng (`spring_kafka_*`, `http_*`, `tasks_*`), đã kiểm.

## 13. Chia PR

| PR | Nội dung | Dùng được gì sau khi merge |
| --- | --- | --- |
| 1 | Policy, Payment: log, outbox, relay, Kafka, ngân hàng, bộ lấy mẫu, bộ lọc; Jaeger trong Compose; ADR-0025; E2E | Một kỳ phí là một vết; từ outbox `ClaimApproved` tới tiền vào tài khoản |
| 2 | `V10`, `0005`, job hồ sơ, AI Service | Thấy thời gian đọc ảnh, thẩm định, lỗi tạm thời |
| 3 | Gateway; chạy thật; ảnh, README, tài liệu demo | Vết bắt đầu từ cú bấm của người dùng |

PR 1 sửa luôn các câu sai ở `docs/architecture.md` mục 9. Mỗi PR cập nhật README, `CLAUDE.md`, `docs/database-schema.md` và runbook phần của mình. Không PR nào sửa `SecurityConfig`, vì hai phiên khác đang sửa file đó.

Thêm vào `CLAUDE.md`: chỗ mới giao việc qua DB phải lưu `traceparent`; thẻ mới phải khai trong danh sách cho phép; lỗi của việc lần vết không được lọt vào luồng tiền.

## 14. Giới hạn đã biết

- **Khoản `UNKNOWN` được đối soát có vết riêng** bắt đầu từ sự kiện kết quả, không nối vào vết cũ. Tìm cả hai bằng mã kỳ phí. Nối lại thì phải thêm cột vào `payment`; chưa đáng.
- **Đối soát lệnh chi không có vết**, vì không có sự kiện nào được ghi. Chỉ có log kèm mã hồ sơ.
- **Kafka nhận nhưng relay không biết** (hết giờ chờ): lần gửi lại có span mới, nên span consumer của lần đầu trỏ tới một cha không có trong Jaeger. Vẫn cùng một vết.
- **Ghi 100% giao dịch.** Đủ cho quy mô này. Hệ thống lớn cần Collector lấy mẫu sau khi biết kết quả: giữ hết giao dịch lỗi và chậm, bỏ bớt giao dịch thường.
- **Chi phí của việc lần vết chưa đo.** Việc 7 (đo tải) chạy cả hai chế độ bật và tắt.

## 15. Ghi chú phỏng vấn

- **Vì sao vết đứt ở outbox, và nối lại thế nào?** Mã vết sống trong luồng đang chạy. Outbox cắt việc thành hai luồng cách nhau cả thời gian lẫn pod, nên mã phải được lưu cạnh việc, cùng transaction, rồi người nhặt việc đọc lên.
- **Lần vết có làm chậm hay làm hỏng lệnh trừ tiền không?** Không. Span ngân hàng ghi sau khi có kết quả, trong khối nuốt lỗi, và gửi đi ở luồng khác. Có test với thư viện ném lỗi ở mọi hàm.
- **Có `correlation_id` rồi, sao cần mã vết?** `correlation_id` trả lời "những dòng nào thuộc hồ sơ này". Mã vết trả lời "việc nào gọi việc nào, mỗi việc mất bao lâu".
