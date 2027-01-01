package com.insurbank.policy.infrastructure.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.policy.application.port.out.OutboxPort;
import com.insurbank.policy.domain.event.ClaimApproved;
import com.insurbank.policy.domain.event.PremiumDue;
import com.insurbank.policy.infrastructure.tracing.Traces;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Ghi sự kiện vào {@code policy.outbox_event} (V3__outbox.sql) trong transaction hiện tại (ADR-0005).
 *
 * <p>Payload là JSONB với đúng tên field của schema Avro; {@link OutboxRelay} chuyển sang Avro khi gửi. Không
 * serialize Avro ở đây vì việc đó cần gọi Schema Registry: Registry sập thì job quét kỳ phí sập theo. Kiểu dữ liệu theo
 * logical type Avro: tiền là chuỗi thập phân (không mất chính xác), thời điểm là epoch millis UTC, ngày là số ngày
 * kể từ 1970-01-01.
 */
@Component
public class JdbcOutboxAdapter implements OutboxPort {

    public static final String TOPIC_PREMIUM_DUE = "insurbank.policy.premium-due.v1";
    public static final String TOPIC_CLAIM_APPROVED = "insurbank.claim.approved.v1";

    private static final String INSERT = """
            INSERT INTO policy.outbox_event
                (id, aggregate_type, aggregate_id, event_type, topic, payload, headers, created_at)
            VALUES (?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?)
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Traces traces;

    public JdbcOutboxAdapter(JdbcTemplate jdbc, ObjectMapper json, Traces traces) {
        this.jdbc = jdbc;
        this.json = json;
        this.traces = traces;
    }

    @Override
    public void append(PremiumDue event) {
        insert(event.eventId(), "PremiumSchedule", event.policyId(), event.eventType(), TOPIC_PREMIUM_DUE,
                payloadOf(event), event.occurredAt());
    }

    @Override
    public void append(ClaimApproved event) {
        insert(event.eventId(), "Claim", event.policyId(), event.eventType(), TOPIC_CLAIM_APPROVED,
                payloadOf(event), event.occurredAt());
    }

    /** {@code aggregate_id} = policyId = Kafka key: giữ thứ tự mọi sự kiện của một hợp đồng. */
    private void insert(
            UUID eventId,
            String aggregateType,
            UUID policyId,
            String eventType,
            String topic,
            Map<String, Object> payload,
            Instant occurredAt) {
        jdbc.update(
                INSERT,
                eventId,
                aggregateType,
                policyId,
                eventType,
                topic,
                toJson(payload),
                toJson(headers(eventId, eventType, payload)),
                Timestamp.from(occurredAt));
    }

    static Map<String, Object> payloadOf(PremiumDue e) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("eventId", e.eventId().toString());
        p.put("occurredAt", e.occurredAt().toEpochMilli());
        p.put("policyId", e.policyId().toString());
        p.put("policyNumber", e.policyNumber());
        p.put("premiumScheduleId", e.premiumScheduleId().toString());
        p.put("installmentNo", e.installmentNo());
        p.put("dueDate", (int) e.dueDate().toEpochDay());
        p.put("amount", e.amount().amount().toPlainString());
        p.put("currency", e.amount().currencyCode());
        p.put("customerRef", e.customerRef());
        p.put("debitAccountRef", e.debitAccountRef());
        p.put("collectAttempt", e.collectAttempt());
        return p;
    }

    static Map<String, Object> payloadOf(ClaimApproved e) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("eventId", e.eventId().toString());
        p.put("occurredAt", e.occurredAt().toEpochMilli());
        p.put("claimId", e.claimId());
        p.put("policyId", e.policyId().toString());
        p.put("policyNumber", e.policyNumber());
        p.put("customerRef", e.customerRef());
        p.put("payoutAccountRef", e.payoutAccountRef());
        p.put("claimedAmount", e.claimed().amount().toPlainString());
        p.put("approvedAmount", e.approved().amount().toPlainString());
        p.put("currency", e.approved().currencyCode());
        p.put("decision", e.decision().name());
        p.put("citedClauses", e.citedClauses());
        p.put("fraudScore", e.fraudScore());
        p.put("assessmentId", e.assessmentId() == null ? null : e.assessmentId().toString());
        p.put("approvedBy", e.approvedBy());
        p.put("approvedAt", e.approvedAt().toEpochMilli());
        return p;
    }

    /**
     * correlation_id lần theo một luồng qua các service (thu phí Policy → Payment → Policy, duyệt claim → chi tiền).
     * Duyệt hồ sơ qua HTTP thì lấy mã hồ sơ, cùng mã với lúc chi lại và đối soát ở Payment. Job chạy theo lịch không có
     * request nào mở đầu, nên lấy chính eventId làm correlation_id.
     *
     * <p>traceparent là mã vết (ADR-0025): relay chạy ở luồng khác, lúc khác, nên mã phải nằm trong dòng outbox.
     */
    private Map<String, Object> headers(UUID eventId, String eventType, Map<String, Object> payload) {
        Map<String, Object> h = new LinkedHashMap<>();
        String fromRequest = MDC.get("correlation_id");
        Object businessId = payload.getOrDefault("claimId", eventId);
        String correlationId = fromRequest != null ? fromRequest : businessId.toString();
        h.put("correlation_id", correlationId);

        Map<String, String> tags = new HashMap<>();
        tags.put("correlation_id", correlationId);
        if (payload.get("premiumScheduleId") instanceof String installmentId) {
            tags.put("installment_id", installmentId);
        }
        traces.forEvent(eventType, tags).ifPresent(traceparent -> h.put(Traces.TRACEPARENT, traceparent));
        return h;
    }

    private String toJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Không serialize được sự kiện outbox", e);
        }
    }
}
