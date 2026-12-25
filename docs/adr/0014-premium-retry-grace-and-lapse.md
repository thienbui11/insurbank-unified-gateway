# ADR-0014: Thu lại kỳ phí, ân hạn và mất hiệu lực hợp đồng

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-05
- **Người quyết định:** Thien

## Bối cảnh

Payment trả về `PaymentSucceeded` / `PaymentFailed` (có cờ `retryable`). Policy phải quyết định:

- khi nào thu lại kỳ thất bại;
- hợp đồng vào ân hạn và mất hiệu lực lúc nào;
- xử lý ra sao khi tiền đã bị trừ nhưng không khớp nghĩa vụ phí (kỳ đã hủy, hợp đồng đã mất hiệu lực, kỳ đã được trả).

`policy-service/CLAUDE.md` mới chỉ phác thảo ("PaymentFailed → OVERDUE, đặt `next_attempt_at`; quá `grace_period_days` thì LAPSED"), chưa đủ chi tiết để hiện thực.

## Quyết định

**Kỳ nợ** là kỳ đã có ít nhất một lần thu thất bại mà chưa trả: `OVERDUE`, hoặc `COLLECTING` với `collect_attempts > 1` (đang thu lại). Điều kiện này có ở `PremiumSchedule.isInArrears()` và lặp lại trong hai câu SQL.

**Thu lại** (`GracePeriodRule`, cấu hình `insurbank.premium-collection.*`):

| Điều kiện khi nhận `PaymentFailed` cho kỳ `COLLECTING` | `next_attempt_at` |
| --- | --- |
| `retryable = true`, số lần thu < `max-collect-attempts` (5), và `now + retry-interval` (1 ngày) vẫn trong ân hạn của kỳ | `now + retry-interval` |
| Các trường hợp còn lại | `NULL`: không tự thu lại, chỉ còn kênh `MANUAL_API` (ADR-0013) |

- Thu tay thất bại cho kỳ `OVERDUE`: giữ nguyên lịch thu lại tự động.
- Mỗi lần thu lại tăng `collect_attempts`, nên Payment nhận khóa idempotency mới `autodebit:{id}:{n}`.

**Ân hạn và mất hiệu lực:**

- Kỳ thu thất bại đầu tiên: hợp đồng `ACTIVE → GRACE`, ghi trong cùng transaction với kỳ `OVERDUE`.
- Trả hết kỳ nợ: `GRACE → ACTIVE`.
- Mất hiệu lực khi ngày nghiệp vụ (giờ Asia/Ho_Chi_Minh) đã qua `due_date + grace_period_days` của **kỳ nợ cũ nhất**. Kiểm tra ở hai nơi:
  - khi nhận `PaymentFailed`;
  - `PolicyLapseJob` lúc 00:15 hằng ngày. Bắt buộc có job này: kỳ thất bại không thể thu lại sẽ không sinh thêm sự kiện nào.
- Khôi phục hiệu lực (`LAPSED → ACTIVE`) là thủ tục riêng, không tự động.
- `DuePremiumJob` chỉ thu kỳ của hợp đồng `ACTIVE`/`GRACE`.

**Tuần tự hóa theo hợp đồng:**

- Consumer kết quả và job mất hiệu lực khóa dòng `policy` (`FOR NO KEY UPDATE`) trước khi quyết định. Nhờ vậy, không bao giờ cho mất hiệu lực một hợp đồng vừa trả đủ.
- `DuePremiumJob` khóa kỳ bằng `FOR UPDATE OF s SKIP LOCKED` và hợp đồng bằng `FOR SHARE OF p SKIP LOCKED`:
  - không phát `PremiumDue` cho hợp đồng vừa bị `LAPSED`;
  - không bao giờ chờ khóa, nên không deadlock với consumer.

**Tiền đã thu nhưng không khớp nghĩa vụ phí:** luôn ghi nhận sự thật, không tự hoàn tiền, phát tín hiệu cho vận hành.

| Tình huống | Xử lý | Outcome (metric `policy.payment.results`) |
| --- | --- | --- |
| Hợp đồng không còn hiệu lực | Kỳ ghi `PAID`, hợp đồng giữ nguyên | `PAID_ON_INACTIVE_POLICY` |
| Kỳ đã `CANCELLED` | Kỳ giữ `CANCELLED`, ghi `last_payment_id` | `PAID_ON_CANCELLED_INSTALLMENT` |
| Kỳ đã `PAID` bởi payment khác | Không ghi đè, log ERROR | `DOUBLE_PAYMENT_DETECTED` |
| Sự kiện lệch dữ liệu (không có kỳ, sai hợp đồng, sai số kỳ, sai số tiền) | Không ghi gì (inbox cũng rollback), gửi `<topic>.DLT` | `InconsistentPaymentResultException` |

## Hệ quả

- Tích cực:
  - Không hợp đồng nào kẹt ở `GRACE` mãi.
  - Lần thu lại là một lệnh mới, có khóa idempotency riêng.
  - Tiền đã di chuyển luôn để lại dấu vết trong kỳ phí hoặc trong DLT.
- Tiêu cực:
  - Định nghĩa kỳ nợ lặp ở Java và SQL.
  - Thêm một job hằng ngày.
  - Hoàn tiền vẫn làm tay (câu hỏi mở Q3).
  - Lịch thu lại cố định, không theo lịch lương của khách.
- Việc kèm theo:
  - Cảnh báo khi các outcome `needsAttention` tăng: đã có từ tuần 11, `PaymentNeedsAttention` ([runbook](../runbook-alerts.md#paymentneedsattention)).
  - CI đăng ký subject `insurbank.payment.{succeeded,failed}.v1.DLT-value`.
  - Hiệu chỉnh `retry-interval` / `max-collect-attempts` theo dữ liệu thật.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Ân hạn tính theo kỳ vừa thất bại thay vì kỳ nợ cũ nhất | Khách nợ nhiều kỳ sẽ được kéo dài ân hạn mỗi lần một kỳ mới thất bại |
| Chỉ xét mất hiệu lực trong consumer | Lỗi không thể thu lại (tài khoản đóng) không có sự kiện tiếp theo, hợp đồng nằm `GRACE` mãi |
| Hủy kỳ tương lai khi hợp đồng `LAPSED` | Khôi phục hiệu lực phải tạo lại lịch; lọc theo trạng thái hợp đồng trong `DuePremiumJob` đơn giản hơn |
| Optimistic lock trên `policy` thay vì `FOR UPDATE` | Job mất hiệu lực đọc kỳ nợ rồi mới quyết định: kỳ vừa được trả ở transaction khác không làm đổi version của `policy`, nên optimistic lock không phát hiện được |
| Gửi sự kiện lệch dữ liệu vào trạng thái `IGNORED` thay vì DLT | Mất dấu một khoản tiền đã trừ; DLT giữ nguyên message để phát lại sau khi sửa |

## Câu trả lời phỏng vấn (1-2 câu)

> Mọi quyết định trên một hợp đồng (ghi kết quả thu, cho mất hiệu lực) đều khóa dòng hợp đồng trước, nên không bao giờ cho mất hiệu lực một hợp đồng vừa trả đủ. Tiền đã thu mà không khớp nghĩa vụ phí thì vẫn được ghi nhận và báo cho vận hành, không bị bỏ qua.
