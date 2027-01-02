package com.insurbank.payment.infrastructure.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.payment.infrastructure.tracing.Traces;
import com.insurbank.payment.infrastructure.tracing.Traces.PendingSpan;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Span;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Gửi sự kiện từ {@code payment.outbox_event} lên Kafka (ADR-0005): đọc theo lô, chuyển JSON → Avro, gửi, đánh dấu.
 *
 * <pre>
 * TX  SELECT ... WHERE status = 'NEW' ORDER BY created_at LIMIT n FOR UPDATE SKIP LOCKED
 *     → gửi cả lô bất đồng bộ (key = aggregate_id = policyId, header event_id, correlation_id, traceparent)
 *     → chờ ack (acks=all, có hạn)  → thành công: SENT | lỗi Kafka: giữ NEW, attempts+1 | payload hỏng: FAILED
 * COMMIT
 * </pre>
 *
 * <ul>
 *   <li><b>SKIP LOCKED</b>: nhiều pod chạy relay cùng lúc thì mỗi pod lấy một phần khác nhau, không pod nào gửi trùng
 *       dòng đang được pod khác giữ.
 *   <li><b>Gửi khi đang giữ khóa dòng</b>: khác quy tắc "không gọi ngoài trong transaction" của nghiệp vụ, vì đây là
 *       cách duy nhất để SKIP LOCKED chia việc mà không cần thêm cột lease. Chỉ khóa dòng outbox (TX nghiệp vụ chỉ
 *       INSERT dòng mới, không đụng dòng bị khóa), lô nhỏ, mọi chờ đợi đều có giới hạn ({@code max.block.ms},
 *       {@code delivery.timeout.ms}, {@code send-timeout}). Kafka chậm thì chỉ relay chậm, thu phí không bị ảnh hưởng.
 *   <li><b>At-least-once</b>: Kafka đã nhận mà commit DB lỗi thì lần sau gửi lại; consumer dedupe bằng {@code event_id}
 *       (inbox). Không bao giờ có chiều ngược lại (đánh SENT mà Kafka chưa nhận).
 * </ul>
 */
@Component
@ConditionalOnProperty(prefix = "insurbank.outbox.relay", name = "enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {

    static final String EVENT_ID_HEADER = "event_id";

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    /** Lô đầy liên tục thì gửi tiếp ngay trong cùng một lượt poll, tối đa từng này lô. */
    private static final int MAX_BATCHES_PER_POLL = 20;
    private static final int MAX_ERROR_LENGTH = 1000;

    /** Dùng partial index {@code ix_outbox_pending} (created_at) WHERE status = 'NEW'. */
    private static final String CLAIM_BATCH = """
            SELECT id, aggregate_id, event_type, topic, payload::text AS payload, headers::text AS headers,
                   created_at, attempts
            FROM payment.outbox_event
            WHERE status = 'NEW'
            ORDER BY created_at
            LIMIT ?
            FOR UPDATE SKIP LOCKED
            """;
    // attempts là SMALLINT: chặn trên để Kafka sập nhiều giờ không làm tràn số và kẹt luôn câu UPDATE
    private static final String MARK_SENT = """
            UPDATE payment.outbox_event
            SET status = 'SENT', sent_at = ?, attempts = LEAST(attempts + 1, 32767), last_error = NULL
            WHERE id = ?
            """;
    private static final String MARK_RETRY = """
            UPDATE payment.outbox_event SET attempts = LEAST(attempts + 1, 32767), last_error = ? WHERE id = ?
            """;
    private static final String MARK_FAILED = """
            UPDATE payment.outbox_event
            SET status = 'FAILED', attempts = LEAST(attempts + 1, 32767), last_error = ?
            WHERE id = ?
            """;
    private static final String OLDEST_NEW = "SELECT min(created_at) FROM payment.outbox_event WHERE status = 'NEW'";

    private static final RowMapper<OutboxRow> ROW_MAPPER = (rs, n) -> new OutboxRow(
            rs.getObject("id", UUID.class),
            rs.getObject("aggregate_id", UUID.class),
            rs.getString("event_type"),
            rs.getString("topic"),
            rs.getString("payload"),
            rs.getString("headers"),
            rs.getTimestamp("created_at").toInstant(),
            rs.getInt("attempts"));

    private final JdbcTemplate jdbc;
    private final KafkaTemplate<String, Object> kafka;
    private final OutboxAvroConverter converter;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final Traces traces;
    private final int batchSize;
    private final Duration sendTimeout;
    private final Counter sent;
    private final Counter retried;
    private final Counter failed;

    public OutboxRelay(
            JdbcTemplate jdbc,
            KafkaTemplate<String, Object> kafka,
            ObjectMapper json,
            PlatformTransactionManager txManager,
            Clock clock,
            MeterRegistry meters,
            Traces traces,
            @Value("${insurbank.outbox.relay.batch-size:100}") int batchSize,
            @Value("${insurbank.outbox.relay.send-timeout-ms:10000}") long sendTimeoutMs) {
        this.jdbc = jdbc;
        this.kafka = kafka;
        this.json = json;
        this.converter = new OutboxAvroConverter(json);
        this.clock = clock;
        this.traces = traces;
        this.batchSize = batchSize;
        this.sendTimeout = Duration.ofMillis(sendTimeoutMs);
        this.tx = new TransactionTemplate(txManager);
        // Đủ cho chờ ack cả lô; quá hạn thì các câu lệnh sau bị hủy thay vì giữ khóa dòng mãi
        this.tx.setTimeout((int) sendTimeout.toSeconds() + 20);
        this.sent = meters.counter("outbox.relay.events", "result", "sent");
        this.retried = meters.counter("outbox.relay.events", "result", "retry");
        this.failed = meters.counter("outbox.relay.events", "result", "failed");
        Gauge.builder("outbox.oldest.new.age", this, OutboxRelay::oldestNewAgeSeconds)
                .baseUnit("seconds")
                .description("Tuổi bản ghi NEW cũ nhất trong outbox; tăng liên tục nghĩa là relay bị kẹt (ADR-0005)")
                .register(meters);
    }

    /** Chạy theo chu kỳ trên mọi pod; SKIP LOCKED chia việc giữa các pod. */
    @Scheduled(
            fixedDelayString = "${insurbank.outbox.relay.poll-interval-ms:500}",
            initialDelayString = "${insurbank.outbox.relay.initial-delay-ms:5000}")
    public void relayPending() {
        for (int i = 0; i < MAX_BATCHES_PER_POLL; i++) {
            BatchResult result = relayBatch();
            // Hết việc, hoặc Kafka đang lỗi: đợi lượt poll sau thay vì dồn dập gửi lại
            if (result.claimed() < batchSize || result.retried() > 0) {
                return;
            }
        }
    }

    /** Gửi một lô trong một transaction. Public để test gọi trực tiếp, không cần chờ scheduler. */
    public BatchResult relayBatch() {
        BatchResult result = tx.execute(status -> {
            List<OutboxRow> rows = jdbc.query(CLAIM_BATCH, ROW_MAPPER, batchSize);
            return rows.isEmpty() ? BatchResult.EMPTY : publish(rows);
        });
        return result != null ? result : BatchResult.EMPTY;
    }

    private BatchResult publish(List<OutboxRow> rows) {
        int failedCount = 0;
        int retryCount = 0;
        List<InFlight> inFlight = new ArrayList<>(rows.size());
        for (OutboxRow row : rows) {
            ProducerRecord<String, Object> record;
            JsonNode headers;
            try {
                headers = headersOf(row);
                record = toProducerRecord(row, headers);
            } catch (OutboxPayloadException e) {
                markFailed(row, e);
                failedCount++;
                continue;
            }
            // Thanh "nằm trong outbox" trên vết (ADR-0025). Chỉ kết thúc khi đã SENT: gửi lỗi thì không có thanh nào
            PendingSpan span = traces.resume(
                    headers.path(Traces.TRACEPARENT).textValue(), "outbox " + row.eventType(), Span.Kind.PRODUCER,
                    row.createdAt());
            span.traceparent().ifPresent(traceparent -> addHeader(record, Traces.TRACEPARENT, traceparent));
            try {
                inFlight.add(new InFlight(row, kafka.send(record), span, tagsOf(row, headers)));
            } catch (RuntimeException e) {
                // send() ném ngay (không lấy được metadata trong max.block.ms, serialize/Schema Registry lỗi): Kafka đang
                // có vấn đề. Dừng lô để không chờ max.block.ms thêm cho từng dòng; các dòng còn lại vẫn NEW, không tăng attempts
                markRetry(row, e);
                retryCount++;
                break;
            }
        }

        long deadline = System.nanoTime() + sendTimeout.toNanos();
        int sentCount = 0;
        for (InFlight f : inFlight) {
            try {
                f.future().get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
                jdbc.update(MARK_SENT, Timestamp.from(clock.instant()), f.row().id());
                f.span().end(f.tags());
                sent.increment();
                sentCount++;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                markRetry(f.row(), e);
                retryCount++;
            } catch (ExecutionException e) {
                markRetry(f.row(), e.getCause() != null ? e.getCause() : e);
                retryCount++;
            } catch (TimeoutException e) {
                // Có thể Kafka vẫn nhận sau đó: lần sau gửi lại, consumer dedupe theo event_id
                markRetry(f.row(), e);
                retryCount++;
            }
        }
        return new BatchResult(rows.size(), sentCount, retryCount, failedCount);
    }

    private ProducerRecord<String, Object> toProducerRecord(OutboxRow row, JsonNode headers) {
        ProducerRecord<String, Object> record = new ProducerRecord<>(
                row.topic(), null, row.aggregateId().toString(), converter.toAvro(row.eventType(), row.payload()));
        // Header nghiệp vụ lưu lúc ghi outbox (correlation_id) đi theo sự kiện. traceparent thì không chép nguyên: bên nhận
        // phải nối vào thanh "nằm trong outbox", và một mã hỏng không được rời service
        for (Map.Entry<String, JsonNode> h : headers.properties()) {
            if (h.getValue().isTextual() && !h.getKey().equals(Traces.TRACEPARENT)) {
                addHeader(record, h.getKey(), h.getValue().textValue());
            }
        }
        record.headers().remove(EVENT_ID_HEADER);
        addHeader(record, EVENT_ID_HEADER, row.id().toString());
        return record;
    }

    private static void addHeader(ProducerRecord<String, Object> record, String name, String value) {
        record.headers().add(name, value.getBytes(StandardCharsets.UTF_8));
    }

    /** Thẻ để tìm vết theo mã nghiệp vụ. Payload tới đây đã đọc được, nên lỗi JSON chỉ còn trên lý thuyết: khi đó bỏ thẻ. */
    private Map<String, String> tagsOf(OutboxRow row, JsonNode headers) {
        Map<String, String> tags = new HashMap<>();
        tags.put("event.type", row.eventType());
        tags.put("attempts", String.valueOf(row.attempts() + 1));
        putText(tags, "correlation_id", headers.path("correlation_id"));
        try {
            putText(tags, "installment_id", json.readTree(row.payload()).path("premiumScheduleId"));
        } catch (JsonProcessingException e) {
            log.debug("Outbox {}: không đọc được payload để gắn thẻ", row.id());
        }
        return tags;
    }

    private static void putText(Map<String, String> tags, String key, JsonNode value) {
        if (value.isTextual()) {
            tags.put(key, value.textValue());
        }
    }

    private JsonNode headersOf(OutboxRow row) {
        try {
            JsonNode node = json.readTree(row.headers() == null ? "{}" : row.headers());
            if (!node.isObject()) {
                throw new OutboxPayloadException("headers phải là JSON object");
            }
            return node;
        } catch (JsonProcessingException e) {
            throw new OutboxPayloadException("headers không phải JSON hợp lệ", e);
        }
    }

    private void markFailed(OutboxRow row, OutboxPayloadException e) {
        // Lỗi dữ liệu không tự hết: gửi lại vô ích, đánh FAILED để không chặn hàng đợi và cảnh báo để sửa tay
        log.error("Outbox {} ({}) không chuyển được sang Avro, đánh dấu FAILED: {}",
                row.id(), row.eventType(), e.getMessage());
        jdbc.update(MARK_FAILED, truncate(e.getMessage()), row.id());
        failed.increment();
    }

    private void markRetry(OutboxRow row, Throwable e) {
        log.warn("Gửi outbox {} ({} → {}) lỗi, giữ NEW để gửi lại: {}", row.id(), row.eventType(), row.topic(), e.toString());
        jdbc.update(MARK_RETRY, truncate(e.toString()), row.id());
        retried.increment();
    }

    private double oldestNewAgeSeconds() {
        try {
            Timestamp oldest = jdbc.queryForObject(OLDEST_NEW, Timestamp.class);
            return oldest == null ? 0 : Duration.between(oldest.toInstant(), clock.instant()).toSeconds();
        } catch (RuntimeException e) {
            return Double.NaN; // DB lỗi: không có số liệu, không làm hỏng lần scrape
        }
    }

    private static String truncate(String value) {
        return value == null || value.length() <= MAX_ERROR_LENGTH ? value : value.substring(0, MAX_ERROR_LENGTH);
    }

    record OutboxRow(
            UUID id,
            UUID aggregateId,
            String eventType,
            String topic,
            String payload,
            String headers,
            Instant createdAt,
            int attempts) {}

    private record InFlight(
            OutboxRow row,
            CompletableFuture<SendResult<String, Object>> future,
            PendingSpan span,
            Map<String, String> tags) {}

    /**
     * Kết quả một lô.
     *
     * @param claimed số dòng lấy được (SKIP LOCKED bỏ qua dòng pod khác đang giữ)
     * @param retried lỗi Kafka tạm thời, vẫn {@code NEW}
     * @param failed payload hỏng, đã chuyển {@code FAILED}
     */
    public record BatchResult(int claimed, int sent, int retried, int failed) {
        static final BatchResult EMPTY = new BatchResult(0, 0, 0, 0);
    }
}
