package com.insurbank.payment.infrastructure.messaging;

/**
 * Message Kafka đọc được nhưng dữ liệu vi phạm quy tắc (VD {@code installmentNo = 0}, mã tiền tệ sai).
 *
 * <p>Giao lại bao nhiêu lần cũng vẫn sai, nên {@link KafkaConsumerConfig} không retry mà chuyển thẳng sang DLT. Chỉ
 * consumer ném lỗi này, và chỉ cho lỗi của chính message; lỗi trong lúc xử lý (DB, Redis, lock bận) được retry.
 */
public class InvalidMessageException extends RuntimeException {

    public InvalidMessageException(String message, Throwable cause) {
        super(message, cause);
    }
}
