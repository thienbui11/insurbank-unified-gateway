/**
 * JdbcOutboxAdapter (ghi outbox_event cùng transaction nghiệp vụ), OutboxRelay (FOR UPDATE SKIP LOCKED, gửi Kafka
 * Avro), OutboxAvroConverter (payload JSONB → Avro theo schema hợp đồng).
 */
package com.insurbank.payment.infrastructure.outbox;
