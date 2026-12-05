package com.insurbank.payment.infrastructure.housekeeping;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.payment.support.AbstractPaymentIT;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Dọn outbox/inbox trên PostgreSQL thật (V6 tạo index). Kiểm tra theo id của chính test, vì bảng dùng chung với các
 * IT khác.
 */
class HousekeepingIT extends AbstractPaymentIT {

    private HousekeepingJob job;

    @BeforeEach
    void setUp() {
        // Batch nhỏ để chứng minh vòng lặp theo lô dọn hết, không chỉ lô đầu
        job = new HousekeepingJob(
                jdbc, Clock.systemUTC(), new SimpleMeterRegistry(), Duration.ofDays(7), Duration.ofDays(30), 3, 100);
    }

    @Test
    @DisplayName("Chỉ xóa outbox SENT quá 7 ngày; NEW và FAILED cũ không bao giờ bị xóa tự động")
    void purgesOnlySentOutboxOlderThanRetention() {
        List<UUID> oldSent = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            oldSent.add(outbox("SENT", 8));
        }
        UUID recentSent = outbox("SENT", 6);
        UUID oldNew = outbox("NEW", 10);
        UUID oldFailed = outbox("FAILED", 10);

        int deleted = job.purgeSentOutbox();

        assertThat(deleted).isGreaterThanOrEqualTo(oldSent.size());
        assertThat(oldSent).allSatisfy(id -> assertThat(outboxExists(id)).isFalse());
        assertThat(outboxExists(recentSent)).isTrue();
        assertThat(outboxExists(oldNew)).as("NEW chưa gửi: xóa là mất sự kiện").isTrue();
        assertThat(outboxExists(oldFailed)).as("FAILED chờ người xử lý").isTrue();
    }

    @Test
    void purgesProcessedEventsOlderThanRetention() {
        UUID old = inbox(31);
        UUID recent = inbox(29);

        job.purgeProcessedEvents();

        assertThat(count("SELECT count(*) FROM payment.processed_event WHERE event_id = ?", old)).isZero();
        assertThat(count("SELECT count(*) FROM payment.processed_event WHERE event_id = ?", recent)).isEqualTo(1);
    }

    @Test
    @DisplayName("Khóa idempotency quá expires_at bị xóa, khóa còn hạn được giữ")
    void purgesExpiredIdempotencyKeys() {
        String expired = idempotencyKey(-1);
        String alive = idempotencyKey(23);

        job.purgeExpiredIdempotencyKeys();

        assertThat(count("SELECT count(*) FROM payment.idempotency_key WHERE idem_key = ?", expired)).isZero();
        assertThat(count("SELECT count(*) FROM payment.idempotency_key WHERE idem_key = ?", alive)).isEqualTo(1);
    }

    @Test
    @DisplayName("V6 tạo đủ index cho hai câu DELETE (migration CONCURRENTLY chạy ngoài transaction)")
    void migrationV6CreatedIndexes() {
        assertThat(jdbc.queryForList(
                        "SELECT indexname FROM pg_indexes WHERE schemaname = 'payment' AND indexname IN (?, ?)",
                        String.class,
                        "ix_outbox_sent_at",
                        "ix_processed_event_processed_at"))
                .containsExactlyInAnyOrder("ix_outbox_sent_at", "ix_processed_event_processed_at");
        assertThat(jdbc.queryForObject(
                        "SELECT bool_and(i.indisvalid) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid"
                                + " WHERE c.relname IN ('ix_outbox_sent_at', 'ix_processed_event_processed_at')",
                        Boolean.class))
                .as("index CONCURRENTLY tạo xong, không bị INVALID")
                .isTrue();
    }

    private UUID outbox(String status, int daysAgo) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO payment.outbox_event
                    (id, aggregate_type, aggregate_id, event_type, topic, payload, status, created_at, sent_at)
                VALUES (?, 'Payment', ?, 'PaymentSucceeded', 'insurbank.payment.succeeded.v1', '{}'::jsonb, ?,
                        now() - make_interval(days => ?),
                        CASE WHEN ? = 'SENT' THEN now() - make_interval(days => ?) END)
                """,
                id,
                UUID.randomUUID(),
                status,
                daysAgo,
                status,
                daysAgo);
        return id;
    }

    private UUID inbox(int daysAgo) {
        UUID eventId = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO payment.processed_event (consumer_group, event_id, processed_at)"
                        + " VALUES ('payment-service', ?, now() - make_interval(days => ?))",
                eventId,
                daysAgo);
        return eventId;
    }

    /** Khóa COMPLETED hết hạn sau {@code hoursLeft} giờ (âm = đã hết hạn). */
    private String idempotencyKey(int hoursLeft) {
        String key = "it-" + UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO payment.idempotency_key
                    (client_id, idem_key, request_hash, status, locked_until, response_status, created_at, expires_at)
                VALUES ('teller-app', ?, repeat('a', 64), 'COMPLETED', now(), 201,
                        now() - interval '1 day' + make_interval(hours => ?), now() + make_interval(hours => ?))
                """,
                key,
                hoursLeft,
                hoursLeft);
        return key;
    }

    private boolean outboxExists(UUID id) {
        return count("SELECT count(*) FROM payment.outbox_event WHERE id = ?", id) == 1;
    }
}
