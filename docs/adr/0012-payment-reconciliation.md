# ADR-0012: Đối soát payment treo bằng tra cứu ngân hàng, lệnh trích nợ có hạn hiệu lực

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Bối cảnh

ADR-0007 để lại hai loại payment chưa có kết quả cuối:

- `UNKNOWN`: gọi ngân hàng bị timeout hoặc lỗi mạng, tiền có thể đã bị trừ.
- `PROCESSING` treo: pod chết sau TX1, có thể trước, trong hoặc sau lời gọi ngân hàng.

Cả hai nằm trong `uq_payment_active_per_installment`, nên kỳ phí bị chặn cho tới khi có người chốt. ADR-0007 chỉ ghi "job đối soát hỏi ngân hàng bằng `payment.id`", chưa nói phải làm gì khi **ngân hàng trả lời "không có lệnh này"**.

Câu trả lời đó không chắc chắn. Lệnh có thể vẫn đang trên đường (hàng đợi, retry ở tầng mạng). Nếu chốt `FAILED` ngay, Policy sẽ thu lại bằng một payment mới, rồi lệnh cũ tới nơi và trừ thêm một lần nữa. Như vậy vi phạm yêu cầu số 1.

## Quyết định

**Lệnh trích nợ có hạn hiệu lực.** `DebitInstruction.expiresAt = payment.createdAt + 2 phút` (`Payment.DEBIT_INSTRUCTION_VALIDITY`). Ngân hàng phải từ chối lệnh đến sau hạn. Hạn được tính từ `created_at` đã lưu nên không cần migration, và use case thu phí lẫn job đối soát luôn ra cùng một giá trị.

**Job đối soát** (`ReconcilePaymentsService`, chạy mỗi 60 s trên mọi pod) xét các payment `PROCESSING`/`UNKNOWN` không đổi trạng thái quá `min-age` (2 phút):

1. Lấy Redis lock `lock:policy:{policyId}` (cùng khóa với thu phí). Lock bận thì bỏ qua, xử lý ở lượt sau. Redis sập thì fail-closed như ADR-0011: không hỏi ngân hàng, không chốt gì.
2. Đọc lại payment. Nếu đã được chốt ở nơi khác thì bỏ qua.
3. `CoreBankPort.inquire(payment.id)` **ngoài transaction**. Job chỉ hỏi, **không bao giờ gửi lại lệnh trừ tiền**.
4. Xử lý theo câu trả lời, trong một transaction có optimistic lock theo `version` vừa đọc:

| Ngân hàng trả lời | Xử lý |
| --- | --- |
| Đã trừ (`Approved`) | `SUCCEEDED` + `bank_reference` + outbox `PaymentSucceeded` |
| Đã từ chối (`Declined`) | `FAILED` + mã lỗi của ngân hàng + outbox `PaymentFailed` (giữ cờ `retryable`) |
| Đang xử lý (`InProgress`) | Giữ nguyên, hỏi lại lượt sau |
| Không có lệnh, **chưa** quá `expiresAt + not-found-grace` (5 phút) | Giữ nguyên: lệnh có thể vẫn đang trên đường |
| Không có lệnh, **đã** quá `expiresAt + not-found-grace` | `FAILED` (`BANK_NOT_RECEIVED`, `retryable = true`) + outbox `PaymentFailed` |
| Lỗi khi hỏi (timeout, 5xx) | Giữ nguyên, hỏi lại lượt sau; lỗi của một payment không dừng cả lượt |

`not-found-grace` bù cho lệch đồng hồ giữa Payment Service và ngân hàng.

**Chạy trên nhiều pod không cần bầu leader.** Đúng đắn đến từ optimistic lock: chỉ một pod cập nhật được `version`, nên chỉ một sự kiện được ghi vào outbox. Redis lock chỉ giảm việc trùng (giống ADR-0006). Tra cứu chỉ đọc nên hỏi hai lần là vô hại.

**Duyệt theo keyset** `(updated_at, id)` trên `ix_payment_reconcile`, mỗi lượt tối đa `max-per-run` (1000). Những payment mà ngân hàng mãi không trả lời sẽ không chiếm hết trang đầu và làm các payment sau bị bỏ đói.

**Giám sát:** gauge `payment.awaiting.reconciliation.oldest.age` (giây) và counter `payment.reconciliation.payments{outcome}`.

## Hệ quả

- Tích cực: payment treo tự được chốt trong vài phút. Không có đường nào khiến một lệnh đến trễ trừ tiền sau khi Payment đã báo thất bại. Không cần migration.
- Tiêu cực: phụ thuộc vào việc ngân hàng **thật** hỗ trợ hạn hiệu lực lệnh và API tra cứu. Nếu ngân hàng không hỗ trợ hạn hiệu lực, trường hợp "không có lệnh" phải chuyển sang xử lý tay (giữ `UNKNOWN`, cảnh báo theo gauge). Lệnh bị ngân hàng xếp hàng quá 2 phút sẽ bị từ chối và kỳ phí được thu lại ở lần sau.
- Việc kèm theo: cảnh báo khi gauge vượt 30 phút. Adapter ngân hàng thật (sau này) phải hiện thực `inquire` và gửi `expiresAt`. Policy coi `BANK_NOT_RECEIVED` như mọi `PaymentFailed` có `retryable = true`.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| "Không có lệnh" → `FAILED` ngay | Lệnh đến trễ trừ tiền sau khi Policy đã thu lại: trừ hai lần |
| "Không có lệnh" → luôn xử lý tay | Pod chết ngay sau TX1 (chưa gửi gì) là ca phổ biến, sẽ chặn kỳ phí cho tới khi có người xử lý |
| Đối soát gửi lại lệnh `debit` cùng `external_ref` (dựa vào idempotency của ngân hàng) | Biến job đối soát thành nơi có thể trừ tiền; vi phạm "timeout không tự retry" (ADR-0007) |
| Gửi lệnh hủy (void) cho `external_ref` rồi mới chốt `FAILED` | Cần API hủy ở ngân hàng, thêm một lời gọi có thể timeout; hạn hiệu lực đạt cùng mục đích mà không cần gọi thêm |
| Lưu `expires_at` thành cột riêng (V6) | Suy ra được từ `created_at`; thêm cột chỉ có lợi nếu hạn khác nhau theo kênh |
| ShedLock / bầu leader cho job | Optimistic lock đã đủ đúng đắn; thêm bảng và thư viện không làm an toàn hơn |

## Câu trả lời phỏng vấn

> Khi chưa chắc thì job đối soát chỉ hỏi ngân hàng, không bao giờ gửi lại lệnh trừ tiền. "Ngân hàng không có lệnh" chỉ được coi là thất bại sau khi lệnh đã hết hạn hiệu lực, vì ngân hàng từ chối lệnh đến trễ, nên Policy thu lại cũng không thể trừ hai lần.
