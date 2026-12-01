package com.insurbank.payment.application.port.out;

import com.insurbank.payment.domain.event.PaymentEvent;

/**
 * Ghi sự kiện vào bảng {@code outbox_event} trong CÙNG transaction với thay đổi nghiệp vụ (ADR-0005).
 *
 * <p>Không gửi Kafka ở đây: OutboxRelay đọc bảng và gửi sau, nên DB commit mà Kafka sập thì sự kiện không mất, DB
 * rollback thì không có sự kiện ma.
 */
public interface OutboxPort {

    void append(PaymentEvent event);
}
