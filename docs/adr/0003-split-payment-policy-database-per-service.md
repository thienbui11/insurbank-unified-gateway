# ADR-0003: Tách Payment và Policy, mỗi service một database

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Bối cảnh

Thu phí (Payment) và quản lý hợp đồng (Policy) có lý do thay đổi khác nhau. Tải dự kiến cũng khác: Payment dồn vào ngày đến hạn và cần độ ổn định cao, Policy chủ yếu đọc. Phần tải là giả định lúc thiết kế, chưa đo; API tra cứu hợp đồng cũng chưa hiện thực. Đề bài ban đầu ghi "Payment & Policy Service" chung.

## Quyết định

Tách thành **hai service**: `payment-service` sở hữu `payment_db` (schema `payment`), `policy-service` sở hữu `policy_db` (schema `policy`). Hai bên **không đọc DB của nhau, không FK chéo**. Giao tiếp bằng sự kiện Avro qua Kafka (choreography):

`PremiumDue` (Policy) → Payment trừ tiền → `PaymentSucceeded` / `PaymentFailed` (Payment) → Policy cập nhật kỳ phí và trạng thái hợp đồng.

Chiều bồi thường (bổ sung 01/12): Policy trừ hạn mức và phát `ClaimApproved` → Payment chi tiền vào tài khoản khách.

## Hệ quả

- Tích cực: scale và deploy độc lập; Policy sập thì Payment vẫn xử lý được các `PremiumDue` đã nằm trong Kafka.
- Tích cực: ranh giới dữ liệu rõ, thể hiện Database-per-Service.
- Tiêu cực: nhất quán cuối cùng (eventual consistency); cần Outbox/Inbox (ADR-0005) và job đối soát.
- Tiêu cực: truy vấn kết hợp (ví dụ báo cáo) phải qua API hoặc read model riêng.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Một service, một DB | Đơn giản hơn nhưng không thể hiện được thiết kế phân tán, tải thu phí ảnh hưởng tra cứu hợp đồng |
| Hai service, REST đồng bộ | Policy phụ thuộc Payment sống; retry REST dễ trừ tiền trùng |
| Two-phase commit (XA) | Khóa tài nguyên hai bên, Kafka không tham gia XA, phức tạp vận hành |

## Câu trả lời phỏng vấn

> Hai service vì hai lý do thay đổi khác nhau; tôi cũng giả định tải của chúng khác nhau, nhưng chưa đo. Không dùng 2PC: trạng thái hội tụ qua sự kiện với Outbox + Inbox, tức một saga choreography đơn giản.
