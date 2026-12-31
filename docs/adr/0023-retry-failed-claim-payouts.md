# ADR-0023: Chi lại khoản bồi thường thất bại bằng một lệnh mới, mỗi hồ sơ chỉ một lệnh còn hiệu lực

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-29
- **Người quyết định:** Thien

## Bối cảnh

Hồ sơ đã duyệt mà ngân hàng từ chối lệnh chi thì khách không nhận được tiền, và hệ thống hết đường đi: không cảnh báo nào bật, `FAILED` là trạng thái cuối, khóa `claim:{claimId}` chỉ cho mỗi hồ sơ một lệnh chi suốt đời. Hóa đơn đã gắn với hồ sơ (ADR-0017) và hạn mức đã trừ, nên khách cũng không nộp lại được. Demo tuần 10 gặp hai ca như vậy.

Mở đường chi lại là mở thêm một đường chi hai lần, nên phải chốt được: khi nào biết chắc tiền chưa đi, và điều gì chặn hai người cùng bấm.

## Quyết định

1. **Chỉ lệnh `FAILED` được chi lại.** Trạng thái này chỉ được ghi khi chắc chắn tiền chưa đi: ngân hàng từ chối, hoặc ngân hàng không có lệnh sau khi lệnh đã hết hạn (ADR-0012). `UNKNOWN` và `PROCESSING` thì chờ đối soát, trả 409.
2. **Chi lại là một lệnh mới, không mở lại lệnh cũ.** `id` là mã lệnh gửi ngân hàng (`external_ref`) và ngân hàng idempotent theo mã đó, nên gửi lại mã cũ chỉ nhận lại lời từ chối cũ. Lệnh mới có hạn 2 phút riêng; đối soát dùng nguyên như cũ. Số tiền và tài khoản nhận chép từ lệnh cũ, người bấm không gửi giá trị nào.
3. **Database giữ hai ràng buộc (V11):**

   | Ràng buộc | Chặn |
   | --- | --- |
   | `uq_disbursement_idempotency`, khóa `retry:{id lệnh thất bại}` | Bấm nhiều lần, nhiều người cùng bấm: một lệnh thất bại chỉ sinh một lệnh chi lại |
   | `uq_disbursement_active_per_claim`: `(claim_id) WHERE status <> 'FAILED'` | Mọi đường khác, kể cả câu SQL tay: một hồ sơ chỉ có một lệnh chưa thất bại |

   Quy tắc cũ "mỗi hồ sơ một lệnh chi" thành "mỗi hồ sơ một lệnh chi còn hiệu lực".
4. **`POST /v1/disbursements/{id}/retry` không nhận `Idempotency-Key`**, ngoại lệ với quy tắc chung của ADR-0006. `id` của lệnh thất bại đã là khóa, và nó chặn được cả hai người khác nhau cùng bấm; khóa do từng client tự sinh thì không.
5. **Người duyệt hồ sơ (`claims:approve`) được bấm, kể cả người đã duyệt chính hồ sơ đó.** Luật bốn mắt (ADR-0022) vẫn nguyên: chi lại không quyết định gì mới, chỉ làm nốt quyết định đã có. `requested_by` ghi lại ai bấm.
6. **Cảnh báo `ClaimPayoutFailed` đo số khoản chưa ai xử lý**, đọc từ DB. Nó bật cho tới khi khoản cuối cùng được chi lại hay chi tay, khác với cảnh báo đếm sự kiện sẽ tự tắt sau một giờ.
7. **Chi tay thì ghi vào hệ thống trước, chuyển tiền sau.** Câu SQL trong [runbook](../runbook-alerts.md) tạo lệnh `SUCCEEDED` trỏ về lệnh thất bại, nên hai ràng buộc trên chặn luôn nút chi lại. Khối SQL tự `BEGIN` và `COMMIT`: người trực chỉ chuyển tiền khi thấy `COMMIT`, không phụ thuộc `psql` của họ có tự commit hay không.

## Hệ quả

- Tích cực: khoản chi thất bại luôn có người được báo và có đường xử lý không cần sửa trạng thái trong DB. Mỗi lần chi là một dòng riêng, giữ đủ dấu vết: thất bại vì sao, ai bấm chi lại.
- Tiêu cực / chi phí:
  - Policy vẫn không biết tiền đã tới khách chưa (chưa có `ClaimPaid`).
  - Không đổi được tài khoản nhận. Tài khoản đã đóng hay không tồn tại phải chi tay: đổi người nhận tiền là đường gian lận quen thuộc, cần thiết kế riêng có hai người duyệt.
  - Chi tay dựa vào người làm đúng thứ tự. Hệ thống không thấy được tiền chuyển ở ngoài, nên ai chuyển trước rồi mới ghi thì vẫn chi hai lần được.
  - `INSERT` lệnh chi phải dùng `ON CONFLICT DO NOTHING` không nêu cột. Nêu một index thì hai luồng chèn cùng lúc nhận lỗi trùng khóa hoặc deadlock ở index kia.
  - Lúc triển khai cuốn chiếu, pod bản cũ còn câu `INSERT` cũ nên có thể gặp đúng lỗi đó: transaction quay lui, Kafka giao lại, không chi thêm.
- Việc phải làm kèm theo: nút "Chi lại" trên trang web (PR riêng). Trước đó người duyệt gọi API từ Console của trang web đã đăng nhập, theo runbook: không client nào trong realm cấp token cho người dùng ngoài đường đăng nhập web.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Chi lại qua Policy: Payment báo thất bại, Policy gửi yêu cầu chi mới | Hai service, hai sự kiện mới, trong khi số tiền đã được quyết định đúng và Payment đủ dữ liệu để làm lại |
| Hủy lần duyệt, trả hạn mức và hóa đơn, khách nộp lại | Khách làm lại từ đầu dù đã được duyệt. Nếu làm sau này thì phải chặn chi lại **trước khi** hủy duyệt |
| Tự động chi lại theo lịch | Tài khoản bị khóa thì gửi lại vẫn bị từ chối; phải có người xác nhận với khách |
| Đưa lệnh cũ từ `FAILED` về `PENDING` | Ngân hàng trả lại lời từ chối cũ theo mã lệnh cũ, và mất dấu vết lần thất bại |
| Chỉ một trong hai ràng buộc | Bỏ thử từng cái: còn index "một lệnh còn hiệu lực" thì người bấm sau nhận lỗi 500 thay vì kết quả; còn khóa `retry:` thì câu SQL tay hay code sai vẫn chèn được lệnh thứ hai. Bỏ cả hai thì 50 người bấm là 50 lần chi |

## Câu trả lời phỏng vấn (1-2 câu)

> Chỉ chi lại khi chắc chắn tiền chưa đi, còn trường hợp chưa rõ thì hỏi ngân hàng chứ không gửi lại. Mỗi lần chi lại là một mã lệnh mới, và database chỉ cho mỗi hồ sơ một lệnh chưa thất bại, nên 50 người cùng bấm vẫn chỉ chi một lần.
