# ADR-0007: Auto-debit bằng hai transaction ngắn kẹp lời gọi ngân hàng

- **Trạng thái:** Accepted (tinh chỉnh so với bản cấu trúc thư mục ban đầu ghi một transaction)
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Bối cảnh

Lời gọi core banking có thể mất vài giây hoặc timeout. Nếu đặt trong `@Transactional`, mỗi request giữ một connection DB suốt thời gian chờ: khi ngân hàng chậm, connection pool cạn và cả service ngừng phục vụ.

## Quyết định

`ExecuteAutoDebitService.execute()`:

1. **TX1 (ngắn):** INSERT `payment` trạng thái `PENDING`. Vi phạm `uq_payment_active_per_installment` → trả về payment đang hiệu lực (idempotent). Sau đó chuyển `PENDING → PROCESSING`.
2. **Ngoài transaction:** gọi ngân hàng với `external_ref = payment.id` (Resilience4j: timeout, circuit breaker; **không** retry tự động lệnh trừ tiền).
3. **TX2 (ngắn):** cập nhật `SUCCEEDED` / `FAILED` / `UNKNOWN` (optimistic lock) + ghi outbox (nếu trạng thái cuối) + đánh dấu idempotency `COMPLETED`, tất cả trong **một commit**.

Ý nghĩa trạng thái: `PENDING` = chắc chắn chưa gọi ngân hàng (retry an toàn); `PROCESSING` = có thể đã gọi, phải đối soát trước khi làm gì tiếp; `UNKNOWN` = timeout, **không tự retry**, job đối soát hỏi lại ngân hàng bằng `payment.id`.

## Hệ quả

- Tích cực: không giữ connection khi chờ mạng; luôn có dấu vết `PENDING` trước khi tiền có thể bị trừ.
- Tiêu cực: cần job đối soát (`ix_payment_reconcile`) cho `PROCESSING`/`UNKNOWN` treo.
- `UNKNOWN` vẫn nằm trong partial unique index nên không ai tạo được payment mới cho kỳ đó cho tới khi đối soát xong.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| Một `@Transactional` bao cả lời gọi ngân hàng | Cạn connection pool khi ngân hàng chậm; rollback không hoàn được tiền đã trừ |
| Tự retry khi timeout | Có thể trừ tiền lần hai nếu lần đầu thực ra đã thành công |

## Câu trả lời phỏng vấn

> Không bao giờ gọi hệ thống ngoài trong transaction DB. Ghi ý định trước (PENDING), gọi ngân hàng, rồi ghi kết quả cùng outbox trong transaction thứ hai; timeout thì đánh dấu UNKNOWN và đối soát, không đoán.
