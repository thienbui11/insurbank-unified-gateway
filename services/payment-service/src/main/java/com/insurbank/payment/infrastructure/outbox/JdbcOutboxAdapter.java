package com.insurbank.payment.infrastructure.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.domain.event.PaymentEvent;
import com.insurbank.payment.domain.event.PaymentFailed;
import com.insurbank.payment.domain.event.PaymentSucceeded;
import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.infrastructure.tracing.Traces;
import java.sql.Timestamp;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Ghi sự kiện vào {@code payment.outbox_event} (V3__outbox.sql) trong transaction hiện tại (ADR-0005).
 *
 * <p>Payload là JSONB với đúng tên field của schema Avro; OutboxRelay (Tuần 3) chuyển sang Avro khi gửi. Không
 * serialize Avro ở đây vì việc đó cần gọi Schema Registry: Registry sập thì thu phí sập theo. Kiểu dữ liệu theo
 * logical type Avro: tiền là chuỗi thập phân (không mất chính xác), thời điểm là epoch millis UTC.
 */
@Component
public class JdbcOutboxAdapter implements OutboxPort {

    public static final String TOPIC_SUCCEEDED = "insurbank.payment.succeeded.v1";
    public static final String TOPIC_FAILED = "insurbank.payment.failed.v1";

    private static final String INSERT = """
            INSERT INTO payment.outbox_event
                (id, aggregate_type, aggregate_id, event_type, topic, payload, headers, created_at)
            VALUES (?, 'Payment', ?, ?, ?, ?::jsonb, ?::jsonb, ?)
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
    public void append(PaymentEvent event) {
        Map<String, Object> payload = payloadOf(event);
        jdbc.update(
                INSERT,
                event.eventId(),
                event.policyId(), // aggregate_id = policyId = Kafka key: giữ thứ tự sự kiện theo hợp đồng
                event.eventType(),
                topicOf(event),
                toJson(payload),
                toJson(headers(event.eventType(), payload)),
                Timestamp.from(event.occurredAt()));
    }

    static String topicOf(PaymentEvent event) {
        return switch (event) {
            case PaymentSucceeded ignored -> TOPIC_SUCCEEDED;
            case PaymentFailed ignored -> TOPIC_FAILED;
        };
    }

    static Map<String, Object> payloadOf(PaymentEvent event) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("eventId", event.eventId().toString());
        p.put("occurredAt", event.occurredAt().toEpochMilli());
        p.put("paymentId", event.paymentId().toString());
        switch (event) {
            case PaymentSucceeded s -> {
                putCharge(p, s.charge());
                p.put("channel", s.channel().name());
                p.put("bankReference", s.bankReference());
                p.put("completedAt", s.completedAt().toEpochMilli());
            }
            case PaymentFailed f -> {
                putCharge(p, f.charge());
                p.put("channel", f.channel().name());
                p.put("failureCode", f.failureCode());
                p.put("failureMessage", f.failureMessage());
                p.put("retryable", f.retryable());
                p.put("completedAt", f.completedAt().toEpochMilli());
            }
        }
        return p;
    }

    private static void putCharge(Map<String, Object> p, InstallmentCharge charge) {
        p.put("policyId", charge.policyId().toString());
        p.put("premiumScheduleId", charge.premiumScheduleId().toString());
        p.put("installmentNo", charge.installmentNo());
        p.put("customerRef", charge.customerRef());
        p.put("amount", charge.amount().amount().toPlainString());
        p.put("currency", charge.amount().currencyCode());
    }

    /**
     * Lưu cạnh sự kiện thứ cần để lần theo một giao dịch qua nhiều service: {@code correlation_id} là mã nghiệp vụ trong log,
     * {@code traceparent} là mã vết (ADR-0025). Relay chạy ở luồng khác, lúc khác, nên mã phải nằm trong dòng outbox.
     */
    private Map<String, Object> headers(String eventType, Map<String, Object> payload) {
        Map<String, Object> h = new LinkedHashMap<>();
        Map<String, String> tags = new HashMap<>();
        tags.put("installment_id", payload.get("premiumScheduleId").toString());
        String correlationId = MDC.get("correlation_id");
        if (correlationId != null) {
            h.put("correlation_id", correlationId);
            tags.put("correlation_id", correlationId);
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
