# ADR-0017: Một hóa đơn chỉ được chi một lần, ràng buộc nằm ở DB của Policy

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-22
- **Người quyết định:** Thien

## Bối cảnh

Điều khoản SK-6.2: "Mỗi hóa đơn chỉ được bồi thường một lần." Lượt demo tuần 10 cho thấy hệ thống không giữ được điều này ([báo cáo, điểm 8](../evals/2026-12-claim-demo-week10.md)): AI có tín hiệu `DUP_INVOICE` nhưng Policy không gửi `history.duplicateOfClaimId`, nên hóa đơn đã chi nộp lại vẫn được tự duyệt.

Chỉ gửi trường đó thì chưa đủ:

- `DUP_INVOICE` là 50 điểm, tức `MANUAL_REVIEW`: người duyệt vẫn bấm Duyệt được.
- Hai hồ sơ chạy song song thì cả hai được thẩm định trước khi hồ sơ kia được chi.
- `POST /v1/claims/{claimId}/approval` không đi qua AI.
- Khóa dòng `policy` chỉ tuần tự hóa các quyết định trong **một** hợp đồng. Cùng một hóa đơn nộp vào hai hợp đồng là hai dòng khóa khác nhau.

## Quyết định

1. **Unique index là chỗ chặn tiền.** `uq_claim_approved_per_invoice` trên `claim (invoice_fingerprint) WHERE status = 'APPROVED'`: một hóa đơn tối đa một claim được duyệt, ở mọi kênh, mọi pod, mọi hợp đồng. Claim `REJECTED` không chiếm hóa đơn.
2. **`duplicateOfClaimId` là lời giải thích.** Policy tra claim đã duyệt trước khi gọi `assess`, để báo cáo có `DUP_INVOICE` và trích SK-6.2. Không có nó tiền vẫn đúng. Cùng ý với ADR-0006: lớp ngoài cho trải nghiệm, lớp đúng đắn ở DB.
3. **`INSERT ... ON CONFLICT DO NOTHING`, rồi mới trừ hạn mức.** Bên thua cuộc đua nhận 0 dòng khi chưa trừ gì, nên transaction của nó dùng tiếp được để lưu báo cáo thẩm định. Kết quả là `DUPLICATE_INVOICE` (422); hồ sơ ở lại `AWAITING_REVIEW` và chỉ từ chối được.
4. **Lưu dấu vân tay, không lưu số hóa đơn.** SHA-256 của `v1|<mã số thuế>|<ký hiệu>|<số>` sau chuẩn hóa. Mã số thuế của hộ kinh doanh là số định danh cá nhân của chủ hộ, lưu thô là trái ADR-0008. Băm không phải mã hóa (đoán đúng bộ ba thì dò được), nên giá trị băm cũng không ra log hay API.
5. **Chỉ hóa đơn tra cứu khớp (`VERIFIED`) mới được tự duyệt.** OCR đọc sai một chữ số là ra một "hóa đơn khác" và lọt qua kiểm trùng; tra cứu khớp cả số, ngày và tổng tiền mới chứng minh bộ ba đọc đúng. `UNVERIFIED` và `MISSING` chờ người duyệt. `CHECK ck_claim_auto_has_invoice` chặn mọi claim tự duyệt thiếu dấu vân tay.
6. **Không có cờ bỏ qua kiểm trùng**, kể cả cho người duyệt.

## Hệ quả

- Tích cực: bất biến kiểm được bằng một câu SQL và một test 50 luồng trên hai hợp đồng; AI Service không đổi dòng code nào; gửi lại một lệnh duyệt đã thành công vẫn nhận kết quả cũ, vì replay được tìm trước bước kiểm trùng.
- Tiêu cực / chi phí:
  - `POST .../approval` thêm trường bắt buộc `invoice` (phá vỡ hợp đồng; trong repo chỉ có test gọi endpoint này). Policy tin bộ ba bên gọi gửi, như đang tin `fraudScore`.
  - Hóa đơn `MISSING` do người duyệt chấp thuận không được DB bảo vệ: không có gì để so.
  - Claim duyệt trước V7 không có dấu vân tay. Production cần điền ngược một lần từ job OCR, trong 7 ngày AI còn giữ kết quả.
  - Hồ sơ đã ở `AWAITING_REVIEW` mà chưa có kết quả kiểm tra hóa đơn (thẩm định từ trước V7, hoặc ở pod bản cũ lúc triển khai cuốn chiếu) cũng không được bảo vệ khi người duyệt chấp thuận, kể cả sau khi mọi pod đã là bản mới. API trả `invoice: null`, trang web cảnh báo; muốn được kiểm thì từ chối rồi nộp lại.
  - Chặn oan có thể xảy ra: người duyệt chấp thuận một hồ sơ `UNVERIFIED` bị đọc nhầm thành số của hóa đơn khác, thì hóa đơn thật mang số đó về sau bị từ chối. Gỡ bằng sửa dữ liệu có kiểm soát.
  - Lệnh chi thất bại hẳn không trả lại hóa đơn, cũng như không hoàn hạn mức (đã ghi ngoài phạm vi tuần 9).
  - Thiếu sổ hóa đơn điện tử (`EINVOICE_REGISTRY_PATH`) thì không hồ sơ nào được tự duyệt.
- Việc phải làm kèm theo: khi triển khai cuốn chiếu, tạm dừng duyệt tay cho tới khi mọi pod là bản mới (claim duyệt qua pod cũ không có dấu vân tay; tự duyệt ở pod cũ bị `CHECK` chặn nên an toàn). Khi mở lại duyệt tay, xem riêng các hồ sơ `AWAITING_REVIEW` có `invoice_check IS NULL`. So ảnh gần trùng (`imagePhashSimilarity`) chưa làm, nên ca H3 đạt 50 điểm thay vì 70.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Chỉ gửi `duplicateOfClaimId` cho AI | Còn ba lỗ: người duyệt, hồ sơ chạy song song, API duyệt trực tiếp |
| AI tự phát hiện trùng | AI không biết claim nào đã duyệt, kết quả OCR bị dọn sau 7 ngày; AI thành bên quyết định tiền |
| Advisory lock theo hóa đơn | Vẫn cần index để giữ bất biến lâu dài, nên khóa thành thừa |
| Khóa dòng `policy` | Không có tác dụng giữa hai hợp đồng |
| Lưu thô bộ ba để dễ tra cứu | Mã số thuế hộ kinh doanh là số định danh cá nhân |

## Câu trả lời phỏng vấn (1-2 câu)

> Fraud Score là lời khuyên và được tính trước khi duyệt; unique index là luật và được kiểm đúng lúc ghi tiền. Hai hợp đồng khác nhau không chung khóa nào, thứ chung duy nhất là hóa đơn, nên ràng buộc phải nằm trên hóa đơn.
