package com.insurbank.policy.infrastructure.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.policy.application.port.out.OutboxPort;
import com.insurbank.policy.domain.event.PremiumDue;
import java.sql.Timestamp;
import java.util.LinkedHashMap;
import java.util.Map;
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

    private static final String INSERT = """
            INSERT INTO policy.outbox_event
                (id, aggregate_type, aggregate_id, event_type, topic, payload, headers, created_at)
            VALUES (?, 'PremiumSchedule', ?, ?, ?, ?::jsonb, ?::jsonb, ?)
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    public JdbcOutboxAdapter(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public void append(PremiumDue event) {
        jdbc.update(
                INSERT,
                event.eventId(),
                event.policyId(), // aggregate_id = policyId = Kafka key: giữ thứ tự sự kiện theo hợp đồng
                event.eventType(),
                TOPIC_PREMIUM_DUE,
                toJson(payloadOf(event)),
                toJson(headers(event)),
                Timestamp.from(event.occurredAt()));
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

    /**
     * correlation_id lần theo một lần thu qua Policy → Payment → Policy. Job chạy theo lịch không có request nào mở
     * đầu, nên lấy chính eventId làm correlation_id.
     */
    private static Map<String, Object> headers(PremiumDue event) {
        Map<String, Object> h = new LinkedHashMap<>();
        String correlationId = MDC.get("correlation_id");
        h.put("correlation_id", correlationId != null ? correlationId : event.eventId().toString());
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
