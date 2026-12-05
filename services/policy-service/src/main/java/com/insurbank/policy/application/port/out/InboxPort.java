package com.insurbank.policy.application.port.out;

import java.util.UUID;

/**
 * Inbox của consumer (ADR-0005): ghi nhận một sự kiện Kafka đã được xử lý, trong CÙNG transaction với thay đổi nghiệp
 * vụ do sự kiện gây ra. Transaction rollback thì inbox cũng rollback, lần giao lại được xử lý lại từ đầu.
 */
public interface InboxPort {

    /** @return {@code true} nếu là lần đầu thấy sự kiện; {@code false} nếu đã xử lý trước đó (Kafka giao lặp) */
    boolean markProcessed(UUID eventId);
}
