package com.insurbank.policy.adapter.in.messaging;

import com.insurbank.events.v1.PaymentFailed;
import com.insurbank.events.v1.PaymentSucceeded;
import com.insurbank.policy.application.command.RecordPaymentFailedCommand;
import com.insurbank.policy.application.command.RecordPaymentSucceededCommand;
import com.insurbank.policy.application.port.in.PaymentResultOutcome;
import com.insurbank.policy.application.port.in.RecordPaymentResultUseCase;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.infrastructure.messaging.InvalidMessageException;
import com.insurbank.policy.infrastructure.tracing.Traces;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Nhận kết quả thu phí từ Payment ({@code insurbank.payment.succeeded.v1}, {@code insurbank.payment.failed.v1}, key =
 * policyId) và chuyển cho {@link RecordPaymentResultUseCase}.
 *
 * <p>Chỉ map message → command → use case. Offset được commit sau khi use case trả về (ack từng record); pod chết giữa
 * chừng thì Kafka giao lại và inbox trả {@code DUPLICATE_EVENT}. Lỗi được xử lý theo {@code KafkaConsumerConfig}: lỗi
 * tạm thời giao lại, message sai hoặc không khớp kỳ phí vào {@code <topic>.DLT}.
 *
 * <p>Metric {@code policy.payment.results{event, outcome, attention}}. {@code attention="true"} (trừ hai lần, thu cho kỳ đã
 * hủy, hợp đồng không còn hiệu lực) làm bật cảnh báo {@code PaymentNeedsAttention}.
 */
@Component
class PaymentResultConsumer {

    static final String CORRELATION_ID = "correlation_id";

    private static final String SUCCEEDED = "PaymentSucceeded";
    private static final String FAILED = "PaymentFailed";

    private static final Logger log = LoggerFactory.getLogger(PaymentResultConsumer.class);

    private final RecordPaymentResultUseCase useCase;
    private final Traces traces;
    private final Map<String, Map<PaymentResultOutcome, Counter>> results;

    PaymentResultConsumer(RecordPaymentResultUseCase useCase, MeterRegistry meters, Traces traces) {
        this.useCase = useCase;
        this.traces = traces;
        this.results = Map.of(SUCCEEDED, counters(SUCCEEDED, meters), FAILED, counters(FAILED, meters));
    }

    /** {@code idIsGroup = false}: group lấy từ {@code spring.kafka.consumer.group-id}, trùng consumer_group của inbox. */
    @KafkaListener(
            id = "payment-succeeded-consumer",
            idIsGroup = false,
            topics = "${insurbank.kafka.topics.payment-succeeded}",
            autoStartup = "${insurbank.kafka.listeners.auto-startup:true}")
    public void onPaymentSucceeded(ConsumerRecord<String, PaymentSucceeded> record) {
        PaymentSucceeded event = requireValue(record);
        handle(record, SUCCEEDED, event.getEventId(), () -> useCase.recordSucceeded(toCommand(event)));
    }

    @KafkaListener(
            id = "payment-failed-consumer",
            idIsGroup = false,
            topics = "${insurbank.kafka.topics.payment-failed}",
            autoStartup = "${insurbank.kafka.listeners.auto-startup:true}")
    public void onPaymentFailed(ConsumerRecord<String, PaymentFailed> record) {
        PaymentFailed event = requireValue(record);
        handle(record, FAILED, event.getEventId(), () -> useCase.recordFailed(toCommand(event)));
    }

    private void handle(
            ConsumerRecord<String, ?> record, String eventType, UUID eventId, Supplier<PaymentResultOutcome> action) {
        // Giữ correlation_id xuyên Policy → Payment → Policy (JdbcOutboxAdapter của Payment chép sang header)
        String correlationId = header(record, CORRELATION_ID);
        String mdcValue = correlationId != null ? correlationId : String.valueOf(eventId);
        try (MDC.MDCCloseable ignored = traces.correlate(mdcValue)) {
            PaymentResultOutcome outcome = action.get();
            results.get(eventType).get(outcome).increment();
            if (outcome.needsAttention()) {
                log.warn("{} {} → {}: cần vận hành xử lý", eventType, eventId, outcome);
            } else {
                log.info("{} {} → {}", eventType, eventId, outcome);
            }
        }
    }

    /** Tạo sẵn mọi tổ hợp bằng 0: chuỗi xuất hiện muộn thì increase() bỏ sót đúng lần trừ hai lần đầu tiên. */
    private static Map<PaymentResultOutcome, Counter> counters(String eventType, MeterRegistry meters) {
        Map<PaymentResultOutcome, Counter> counters = new EnumMap<>(PaymentResultOutcome.class);
        for (PaymentResultOutcome outcome : PaymentResultOutcome.values()) {
            counters.put(outcome, meters.counter(
                    "policy.payment.results",
                    "event", eventType,
                    "outcome", outcome.name(),
                    "attention", String.valueOf(outcome.needsAttention())));
        }
        return counters;
    }

    static RecordPaymentSucceededCommand toCommand(PaymentSucceeded e) {
        try {
            return new RecordPaymentSucceededCommand(
                    e.getEventId(),
                    e.getPaymentId(),
                    e.getPolicyId(),
                    e.getPremiumScheduleId(),
                    e.getInstallmentNo(),
                    Money.of(e.getAmount(), e.getCurrency()),
                    e.getChannel(),
                    e.getCompletedAt());
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new InvalidMessageException("PaymentSucceeded " + e.getEventId() + " không hợp lệ: " + ex.getMessage(), ex);
        }
    }

    static RecordPaymentFailedCommand toCommand(PaymentFailed e) {
        try {
            return new RecordPaymentFailedCommand(
                    e.getEventId(),
                    e.getPaymentId(),
                    e.getPolicyId(),
                    e.getPremiumScheduleId(),
                    e.getInstallmentNo(),
                    Money.of(e.getAmount(), e.getCurrency()),
                    e.getChannel(),
                    e.getFailureCode(),
                    e.getRetryable(),
                    e.getCompletedAt());
        } catch (IllegalArgumentException | NullPointerException ex) {
            throw new InvalidMessageException("PaymentFailed " + e.getEventId() + " không hợp lệ: " + ex.getMessage(), ex);
        }
    }

    private static <V> V requireValue(ConsumerRecord<String, V> record) {
        if (record.value() == null) {
            throw new InvalidMessageException(
                    "Message rỗng tại " + record.topic() + "-" + record.partition() + "@" + record.offset(), null);
        }
        return record.value();
    }

    private static String header(ConsumerRecord<?, ?> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null || header.value() == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
