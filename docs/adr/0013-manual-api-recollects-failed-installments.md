# ADR-0013: MANUAL_API chỉ thu lại kỳ phí đã thất bại, dữ liệu kỳ lấy từ lần thu trước

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-04
- **Người quyết định:** Thien

## Bối cảnh

`POST /v1/payments` (kênh `MANUAL_API`) nhận `premiumScheduleId` + `amount`. Để trừ tiền, Payment còn cần `policyId`, `customerRef` và tài khoản trích nợ. Các dữ liệu này nằm ở Policy DB, mà Payment không được đọc (ADR-0003). Cũng không thể nhận chúng từ client, vì như vậy client có thể trừ tiền một tài khoản bất kỳ.

Câu hỏi mở Q1 (MANUAL_API có được thu kỳ đang `COLLECTING` không) có mặc định là **không**.

## Quyết định

**MANUAL_API chỉ dùng để thu lại kỳ phí mà lần thu gần nhất đã `FAILED`.** Dữ liệu kỳ phí (`InstallmentCharge`: hợp đồng, kỳ, khách hàng, tài khoản, số tiền) được lấy từ payment `FAILED` gần nhất của kỳ đó, tra bằng `ix_payment_schedule` (V7).

| Payment mới nhất của kỳ | Kết quả |
| --- | --- |
| Không có | 422 `INSTALLMENT_NOT_COLLECTABLE` |
| `SUCCEEDED` | 409 `INSTALLMENT_ALREADY_PAID` |
| `PENDING` / `PROCESSING` / `UNKNOWN` | 409 `PAYMENT_IN_PROGRESS` (Q1 mặc định) |
| `FAILED`, `amount` khác phí của kỳ | 422 `AMOUNT_MISMATCH` |
| `FAILED`, đúng số tiền | Thu bằng `InstallmentCharge` của payment đó, kênh `MANUAL_API` |

`amount` của client chỉ dùng để đối chiếu (client đang nhìn đúng kỳ, đúng số tiền), không bao giờ được dùng làm số tiền trừ.

**Idempotency nằm trong use case, không ở filter HTTP.** ADR-0007 yêu cầu đánh dấu `idempotency_key` là `COMPLETED` cùng commit với kết quả trừ tiền (TX2). Filter chạy ngoài transaction của use case nên luôn để lại khe hở giữa hai commit. Thứ tự xử lý:

1. Claim khóa (transaction riêng, commit ngay).
2. Tìm payment theo `payment.idempotency_key` của chính request.
3. Chọn nguồn theo bảng trên.
4. Redis lock theo hợp đồng.
5. TX1 → gọi ngân hàng → TX2 (kết quả + outbox + `COMPLETED`).

Lời gọi ngân hàng và việc chốt kết quả dùng chung `BankDebitStep` với auto-debit.

**`payment.idempotency_key` của MANUAL_API** = `manual:` + SHA-256(clientId, Idempotency-Key, request_hash). Giá trị này cố định theo request, nên sau lỗi 5xx (khóa idempotency bị xóa theo ADR-0006) lần gửi lại tìm thấy payment đã tạo thay vì trừ tiền lần nữa.

## Hệ quả

- Tích cực:
  - Không thêm phụ thuộc đồng bộ Payment → Policy, không thêm contract sự kiện.
  - Client không bao giờ chọn được tài khoản bị trừ tiền.
  - Q1 được thực thi bằng chính partial unique index và dữ liệu Payment đang có.
- Tiêu cực:
  - Không thu trước được kỳ chưa đến hạn (chưa từng có `PremiumDue`).
  - Payment không thấy trạng thái bên Policy. Nếu hợp đồng bị hủy sau lần thu thất bại, Payment vẫn thu được; Policy phải xử lý `PaymentSucceeded` cho kỳ `CANCELLED` (hoàn tiền).
  - Trong khoảng giữa lúc Policy phát `PremiumDue` mới và lúc Payment nhận nó, MANUAL_API có thể đi trước. Khi đó auto-debit sẽ thấy payment còn hiệu lực và trả lại nó, nên không trừ trùng.
- Việc kèm theo:
  - ~~Phân quyền theo scope/role khi có Keycloak realm.~~ Xong 21/12/2026: `POST /v1/payments` và `GET /v1/payments/{id}` cần scope `payments:collect`, Keycloak chỉ cấp qua vai trò `payments-collector`. Vai trò này tách khỏi `claims-submitter`/`claims-approver`: người nhập hay duyệt hồ sơ bồi thường đăng nhập cùng trang web nhưng không trừ được tiền của khách. Realm không gán vai trò này cho người dùng demo nào.
  - Nếu cần thu trước kỳ chưa đến hạn: ADR mới với read model kỳ phí từ sự kiện.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Payment gọi REST sang Policy lấy kỳ phí | Thêm phụ thuộc đồng bộ (Policy chậm/sập thì API thu phí sập theo), lệch bảng giao tiếp ở `architecture.md` |
| Read model kỳ phí từ sự kiện `PremiumScheduled` mới | Đúng tinh thần event-driven nhất nhưng cần contract mới, sửa Policy cùng PR; chưa cần khi chỉ thu lại kỳ thất bại |
| Client gửi kèm tài khoản trích nợ | Client trừ được tiền tài khoản bất kỳ |
| Idempotency bằng filter HTTP | Không ghi `COMPLETED` cùng commit với kết quả trừ tiền được (ADR-0007) |

## Câu trả lời phỏng vấn

> API thu thủ công không bao giờ nhận tài khoản từ client: nó chỉ thu lại kỳ mà auto-debit đã thất bại, bằng đúng dữ liệu của lần thu đó. Idempotency nằm trong use case để trạng thái `COMPLETED` của khóa được commit cùng kết quả trừ tiền.
