package com.insurbank.payment.infrastructure.outbox;

/**
 * Payload của một dòng outbox không chuyển được sang Avro theo schema hợp đồng (thiếu field, sai kiểu, tiền quá 2
 * chữ số thập phân, loại sự kiện lạ).
 *
 * <p>Đây là lỗi vĩnh viễn: dữ liệu trong DB không tự thay đổi, gửi lại bao nhiêu lần cũng hỏng. Relay đánh dấu dòng đó
 * {@code FAILED} để nó không chiếm chỗ trong hàng đợi, khác với lỗi Kafka tạm thời (giữ {@code NEW}, gửi lại sau).
 */
class OutboxPayloadException extends RuntimeException {

    OutboxPayloadException(String message) {
        super(message);
    }

    OutboxPayloadException(String message, Throwable cause) {
        super(message, cause);
    }
}
