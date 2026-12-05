/**
 * Transactional outbox (ADR-0005), cùng khuôn với Payment: {@code JdbcOutboxAdapter} ghi trong transaction nghiệp vụ,
 * {@code OutboxRelay} chuyển JSON → Avro và gửi Kafka.
 */
package com.insurbank.policy.infrastructure.outbox;
