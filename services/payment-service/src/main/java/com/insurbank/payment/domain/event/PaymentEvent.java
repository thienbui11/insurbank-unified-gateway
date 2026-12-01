package com.insurbank.payment.domain.event;

import java.time.Instant;
import java.util.UUID;

/**
 * Sự kiện miền của Payment, được ghi vào outbox cùng transaction với thay đổi trạng thái (ADR-0005).
 *
 * <p>Đây là POJO thuần, khác với class Avro sinh tự động từ {@code contracts/events}: domain không phụ thuộc định
 * dạng truyền tải. {@code eventId} chính là {@code outbox_event.id} và header {@code event_id} trên Kafka.
 */
public sealed interface PaymentEvent permits PaymentSucceeded, PaymentFailed {

    UUID eventId();

    Instant occurredAt();

    UUID paymentId();

    /** Khóa Kafka: mọi sự kiện của một hợp đồng vào cùng partition, giữ thứ tự. */
    UUID policyId();

    /** Tên sự kiện, trùng tên record Avro. */
    String eventType();
}
