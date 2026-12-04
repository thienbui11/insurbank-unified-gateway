package com.insurbank.payment.infrastructure.housekeeping;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Dọn bảng kỹ thuật theo thời hạn lưu (ADR-0006, ADR-0011, {@code docs/database-schema.md}):
 *
 * <ul>
 *   <li>{@code outbox_event} đã {@code SENT} quá {@code outbox-sent-retention} (7 ngày). {@code NEW} chưa gửi và
 *       {@code FAILED} (payload hỏng, cần người xem) <b>không bao giờ</b> bị xóa tự động.
 *   <li>{@code processed_event} quá {@code processed-event-retention} (30 ngày, dài hơn retention của topic Kafka).
 *       Một sự kiện cũ hơn thế bị giao lại (VD reset offset) vẫn không trừ tiền lần hai: use case tra
 *       {@code payment.idempotency_key} trước khi làm gì, và payment không bao giờ bị xóa.
 *   <li>{@code idempotency_key} quá {@code expires_at} (24 giờ, ADR-0006): sau đó client dùng lại khóa thì được xử lý
 *       như request mới; payment cũ vẫn chặn thu trùng bằng partial unique index.
 * </ul>
 *
 * <p><b>Xóa theo lô</b>, mỗi lô một câu {@code DELETE} tự commit: transaction ngắn, WAL và khóa dòng nhỏ, không làm
 * nghẽn thu phí. {@code FOR UPDATE SKIP LOCKED} trong truy vấn con cho phép nhiều pod cùng chạy mà không chờ nhau hay
 * xóa trùng, nên không cần bầu leader.
 */
@Component
@ConditionalOnProperty(prefix = "insurbank.housekeeping", name = "enabled", havingValue = "true", matchIfMissing = true)
public class HousekeepingJob {

    /** Chặn cấu hình nhầm (VD {@code 30m} thay vì {@code 30d}) xóa sạch inbox đang dùng để chống xử lý lặp. */
    static final Duration MIN_RETENTION = Duration.ofDays(1);

    private static final Logger log = LoggerFactory.getLogger(HousekeepingJob.class);

    /** Dùng partial index {@code ix_outbox_sent_at} (V6). */
    private static final String DELETE_SENT_OUTBOX = """
            DELETE FROM payment.outbox_event
            WHERE id IN (
                SELECT id FROM payment.outbox_event
                WHERE status = 'SENT' AND sent_at < ?
                ORDER BY sent_at
                LIMIT ?
                FOR UPDATE SKIP LOCKED)
            """;
    /** Dùng index {@code ix_processed_event_processed_at} (V6). */
    private static final String DELETE_PROCESSED_EVENTS = """
            DELETE FROM payment.processed_event
            WHERE (consumer_group, event_id) IN (
                SELECT consumer_group, event_id FROM payment.processed_event
                WHERE processed_at < ?
                ORDER BY processed_at
                LIMIT ?
                FOR UPDATE SKIP LOCKED)
            """;

    /** Dùng index {@code ix_idem_expires} (V2). */
    private static final String DELETE_EXPIRED_IDEMPOTENCY_KEYS = """
            DELETE FROM payment.idempotency_key
            WHERE (client_id, idem_key) IN (
                SELECT client_id, idem_key FROM payment.idempotency_key
                WHERE expires_at < ?
                ORDER BY expires_at
                LIMIT ?
                FOR UPDATE SKIP LOCKED)
            """;

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Duration outboxSentRetention;
    private final Duration processedEventRetention;
    private final int batchSize;
    private final int maxBatchesPerRun;
    private final Counter outboxDeleted;
    private final Counter inboxDeleted;
    private final Counter idempotencyDeleted;

    public HousekeepingJob(
            JdbcTemplate jdbc,
            Clock clock,
            MeterRegistry meters,
            @Value("${insurbank.housekeeping.outbox-sent-retention:7d}") Duration outboxSentRetention,
            @Value("${insurbank.housekeeping.processed-event-retention:30d}") Duration processedEventRetention,
            @Value("${insurbank.housekeeping.batch-size:5000}") int batchSize,
            @Value("${insurbank.housekeeping.max-batches-per-run:200}") int maxBatchesPerRun) {
        requireRetention("outbox-sent-retention", outboxSentRetention);
        requireRetention("processed-event-retention", processedEventRetention);
        if (batchSize <= 0 || maxBatchesPerRun <= 0) {
            throw new IllegalArgumentException("batch-size và max-batches-per-run phải dương");
        }
        this.jdbc = jdbc;
        this.clock = clock;
        this.outboxSentRetention = outboxSentRetention;
        this.processedEventRetention = processedEventRetention;
        this.batchSize = batchSize;
        this.maxBatchesPerRun = maxBatchesPerRun;
        this.outboxDeleted = meters.counter("housekeeping.deleted.rows", "table", "outbox_event");
        this.inboxDeleted = meters.counter("housekeeping.deleted.rows", "table", "processed_event");
        this.idempotencyDeleted = meters.counter("housekeeping.deleted.rows", "table", "idempotency_key");
    }

    /** Mặc định 03:30 giờ Việt Nam mỗi ngày, ngoài giờ thu phí cao điểm. */
    @Scheduled(
            cron = "${insurbank.housekeeping.cron:0 30 3 * * *}",
            zone = "${insurbank.housekeeping.zone:Asia/Ho_Chi_Minh}")
    public void run() {
        try {
            purgeSentOutbox();
            purgeProcessedEvents();
            purgeExpiredIdempotencyKeys();
        } catch (RuntimeException e) {
            // Dọn dẹp lỗi không ảnh hưởng nghiệp vụ: lần chạy sau làm tiếp từ chỗ còn lại
            log.warn("Dọn dữ liệu lỗi, chạy lại ở lần sau: {}", e.toString());
        }
    }

    /** Xóa outbox {@code SENT} quá hạn. Public để IT gọi trực tiếp. */
    public int purgeSentOutbox() {
        int deleted = deleteInBatches(DELETE_SENT_OUTBOX, clock.instant().minus(outboxSentRetention));
        outboxDeleted.increment(deleted);
        log.info("Dọn outbox_event SENT trước {} ngày: {} dòng", outboxSentRetention.toDays(), deleted);
        return deleted;
    }

    /** Xóa inbox quá hạn. Public để IT gọi trực tiếp. */
    public int purgeProcessedEvents() {
        int deleted = deleteInBatches(DELETE_PROCESSED_EVENTS, clock.instant().minus(processedEventRetention));
        inboxDeleted.increment(deleted);
        log.info("Dọn processed_event trước {} ngày: {} dòng", processedEventRetention.toDays(), deleted);
        return deleted;
    }

    /** Xóa khóa idempotency đã quá {@code expires_at}. Public để IT gọi trực tiếp. */
    public int purgeExpiredIdempotencyKeys() {
        int deleted = deleteInBatches(DELETE_EXPIRED_IDEMPOTENCY_KEYS, clock.instant());
        idempotencyDeleted.increment(deleted);
        log.info("Dọn idempotency_key hết hạn: {} dòng", deleted);
        return deleted;
    }

    private int deleteInBatches(String sql, Instant cutoff) {
        int total = 0;
        for (int i = 0; i < maxBatchesPerRun; i++) {
            int deleted = jdbc.update(sql, Timestamp.from(cutoff), batchSize);
            total += deleted;
            if (deleted < batchSize) {
                break;
            }
        }
        return total;
    }

    private static void requireRetention(String name, Duration retention) {
        if (retention == null || retention.compareTo(MIN_RETENTION) < 0) {
            throw new IllegalArgumentException(name + " phải ít nhất " + MIN_RETENTION + ", đang là " + retention);
        }
    }
}
