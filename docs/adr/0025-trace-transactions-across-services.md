# ADR-0025: Một giao dịch là một vết, mã vết được lưu cạnh việc giao qua DB

- **Trạng thái:** Accepted; không thay ADR-0018
- **Ngày:** 2027-01-01
- **Người quyết định:** Thien

## Bối cảnh

Ngày 31/12/2026, hồ sơ H5 mất 12 phút 22 giây từ lúc nộp tới lúc chờ duyệt. Muốn biết thời gian đi đâu phải mở bốn file log và ghép giờ bằng tay: 9 phút 50 giây đọc ảnh, 30 giây chờ vì một lỗi token, 1 phút 57 giây thẩm định.

Policy và Payment đã có thư viện lần vết, nhưng không gửi vết đi đâu, và vết đứt ở mọi chỗ giao việc qua DB: outbox, hồ sơ chờ xử lý, job đọc ảnh. Người nhặt việc là một job khác, ở luồng khác, có khi ở pod khác, và không biết ai đã giao.

ADR-0018 từng loại bộ OpenTelemetry vì nó không giúp *phát hiện* thêm sự cố. Điều đó vẫn đúng, và cảnh báo vẫn dùng số liệu. ADR này trả lời câu hỏi khác: đã biết có chuyện, thì chuyện nằm ở đâu.

## Quyết định

1. **Lưu `traceparent` cạnh việc được giao, trong cùng transaction.** Người nhặt việc mở span nối tiếp mã đó. Với outbox, span bắt đầu từ `created_at` và kết thúc khi Kafka xác nhận, nên nó đo cả thời gian nằm chờ. Mã lưu trong DB thiếu hoặc hỏng thì bỏ qua, việc vẫn chạy.
2. **Lần vết không bao giờ làm hỏng giao dịch.** Code của service chỉ gọi thư viện qua `Traces`, và không phương thức nào của lớp đó ném lỗi ra ngoài. Những chỗ Spring tự gọi thư viện (Kafka listener, request HTTP, job hẹn giờ) được `TracingHandlerGuard` bọc lại: Spring Kafka mở span trước khối `try` của nó, nên không bọc thì một lỗi ở đó làm mất sự kiện trong lô hoặc dừng hẳn consumer. Span của lời gọi ngân hàng chỉ được ghi sau khi đã có kết quả. Việc gửi chạy ở luồng riêng: hàng đợi đầy thì bỏ span, gửi lỗi thì không gửi lại.
3. **Chỉ giao dịch mới mở được vết.** Ở Policy và Payment, chỉ một sự kiện ghi vào outbox mà không có vết nào đang được ghi mới mở vết mới. Các job quét khoảng 5 lần mỗi giây, hơn 400.000 lượt rỗng mỗi ngày, không lượt nào được lên Jaeger. Request HTTP theo quyết định của bên gọi; Gateway mở vết cho request ghi, không mở cho request đọc.
4. **Danh sách thẻ cho phép, không phải danh sách cấm.** Mọi span đi qua `AllowlistedSpanExporter` trước khi rời service. Thư viện tự ghi URL đầy đủ (có mã tài khoản) và nguyên thông điệp lỗi (có thể có tham số SQL); sau bộ lọc chỉ còn URI dạng mẫu và tên loại exception. `tracestate` do bên gọi tự đặt cũng bị bỏ. Thẻ mới mà quên khai thì mất thẻ, không lộ dữ liệu.
5. **Mặc định tắt.** Không khai `MANAGEMENT_OTLP_TRACING_ENDPOINT` thì không gửi gì. Biến này không nằm trong `application.yml`, kể cả giá trị rỗng, vì Spring Boot bật bộ gửi khi thuộc tính tồn tại.
6. **Jaeger một container, lưu trong bộ nhớ,** trong profile `observability`, giữ tối đa 5.000 vết, chỉ mở ở `127.0.0.1`.
7. **Giữ cả hai mã.** `correlation_id` là mã nghiệp vụ, sống qua nhiều vết và còn nguyên khi lần vết tắt. Mã vết cho biết việc nào gọi việc nào và mỗi việc mất bao lâu. Mỗi dòng log của service Java in cả hai.

Hiện thực theo ba PR: (1) Policy, Payment, Jaeger; (2) job hồ sơ và AI Service; (3) Gateway.

## Hệ quả

- Tích cực:
  - Một kỳ phí là một vết sáu thanh, từ lúc Policy phát `PremiumDue` tới lúc Policy ghi nhận đã thu. Từ request duyệt hồ sơ tới lúc ngân hàng ghi có là một vết bốn thanh. Test end-to-end đọc lại từ Jaeger và so đúng danh sách.
  - 50 lần giao cùng lúc với nơi nhận vết đã chết: vẫn trừ tiền đúng một lần (`AutoDebitWithDeadTraceReceiverIT`).
  - Thư viện lần vết hỏng ngay trong consumer: kỳ phí vẫn được thu, sự kiện kế tiếp không bị chặn (`ConsumerTracingIT`).
- Tiêu cực / chi phí:
  - Chỗ mới nào giao việc qua DB mà quên lưu `traceparent` thì vết đứt ở đó, và không có gì báo.
  - `Traces`, bộ lọc và bộ lấy mẫu được chép ở mỗi service Java, như `OutboxRelay`.
  - Mỗi service thêm bộ gửi OTLP. Dùng bộ gửi của JDK thay cho OkHttp mặc định: bớt OkHttp và Okio phải theo dõi lỗ hổng (ADR-0024).
  - Chưa đo lần vết làm chậm bao nhiêu. Việc đo tải sẽ chạy cả hai chế độ bật và tắt.
- Giới hạn đã biết:
  - Hồ sơ cần người duyệt có hai vết (nộp, duyệt), vì người duyệt có thể mở hồ sơ sau ba ngày. Tìm cả hai bằng `correlation_id`, là mã hồ sơ.
  - Khoản `UNKNOWN` được đối soát có vết riêng, bắt đầu từ sự kiện kết quả. Tìm bằng `installment_id`. Đối soát lệnh chi và chi lại không ghi sự kiện nào, nên không mở vết, chỉ có log kèm mã hồ sơ.
  - Lời gọi ngân hàng ngoài một vết đang được ghi thì không có thanh: câu hỏi của job đối soát, và request thu tay hay chi lại mà bên gọi không gửi mã vết.
  - Transaction phát kỳ phí bị quay lui để lại một thanh `PremiumDue` đơn độc. Không có thanh `outbox` ở dưới thì sự kiện chưa được gửi; có dòng trong `outbox_event` hay không mới nói được nó đang kẹt hay chưa từng được ghi.
  - Kafka đã nhận mà relay hết giờ chờ: lần gửi lại là một span mới, và span bên nhận của lần đầu trỏ tới một cha không có trong Jaeger. Vẫn cùng một vết.
  - Ghi 100% giao dịch. Đủ cho quy mô này; hệ thống lớn cần Collector lấy mẫu sau khi biết kết quả, để giữ hết giao dịch lỗi và chậm.
  - Tới khi PR 3 xong, Gateway chưa bỏ `traceparent` do bên ngoài gửi vào. Lúc đó người ngoài chọn được mã vết của request mình gửi; họ không đọc được vết nào và không đổi được kết quả nào.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Java agent của OpenTelemetry | Gần như không sửa code, nhưng agent không biết bảng outbox là hàng đợi: vết vẫn đứt đúng ở chỗ cần nhất |
| Chỉ in `correlation_id` ra log | Rẻ nhất, và đã làm kèm. Vẫn phải ghép giờ bằng tay |
| Lấy mẫu theo tỷ lệ | Mất phần lớn giao dịch thật mà vẫn còn lượt quét rỗng |
| Danh sách thẻ cấm | Nâng thư viện thêm một thẻ mới là lộ dữ liệu mà không ai biết |
| Collector, Tempo, Loki | Thêm ba thành phần để vận hành. Một Jaeger là đủ cho câu hỏi cần trả lời |
| Nối mọi bước của hồ sơ thành một vết | Một vết dài ba ngày thì mọi thanh khác co lại thành vạch |

## Câu trả lời phỏng vấn (1-2 câu)

> Mã vết sống trong luồng đang chạy, còn outbox cắt việc thành hai luồng cách nhau cả thời gian lẫn pod, nên tôi lưu mã cạnh việc trong cùng transaction và để relay nối tiếp. Việc ghi vết luôn đứng sau kết quả của ngân hàng và không ném lỗi, nên Jaeger chết thì mất vết chứ không mất tiền.
