package com.insurbank.payment.application.port.out;

import java.util.UUID;

/**
 * Inbox của consumer (ADR-0005): ghi nhận một sự kiện Kafka đã được nhận, trong CÙNG transaction với thay đổi
 * nghiệp vụ do sự kiện đó gây ra.
 *
 * <p>Cùng transaction là điểm mấu chốt: nếu đánh dấu "đã xử lý" ở một transaction riêng rồi pod chết trước khi ghi
 * thay đổi nghiệp vụ, lần giao lại sẽ bị bỏ qua và sự kiện mất hẳn.
 */
public interface InboxPort {

    /**
     * Ghi {@code eventId} vào inbox nếu chưa có.
     *
     * <p>Hai transaction cùng ghi một {@code eventId}: transaction sau chờ transaction trước kết thúc (khóa chính),
     * rồi nhận {@code false} nếu transaction trước đã commit.
     *
     * @return {@code true} nếu đây là lần đầu thấy sự kiện; {@code false} nếu sự kiện đã được ghi trước đó (giao lặp)
     */
    boolean markProcessed(UUID eventId);
}
