package com.insurbank.payment.adapter.in.messaging;

import com.insurbank.events.v1.PremiumDue;
import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.in.AutoDebitResult;
import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.infrastructure.messaging.InvalidMessageException;
import com.insurbank.payment.infrastructure.tracing.Traces;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Nhận {@code PremiumDue} (topic {@code insurbank.policy.premium-due.v1}, key = policyId) và thu phí tự động.
 *
 * <p>Chỉ map message → command → gọi use case. Inbox, Redis lock và chống trừ trùng nằm trong use case; offset chỉ
 * được commit sau khi use case trả về (ack từng record), nên pod chết giữa chừng thì Kafka giao lại và use case trả
 * về payment cũ thay vì trừ tiền lần hai. Lỗi nổi lên được xử lý theo {@code KafkaConsumerConfig}: lỗi tạm thời giao
 * lại, message sai vào DLT.
 */
@Component
class PremiumDueConsumer {

    static final String CORRELATION_ID = "correlation_id";

    private static final Logger log = LoggerFactory.getLogger(PremiumDueConsumer.class);

    private final ExecuteAutoDebitUseCase autoDebit;
    private final Traces traces;

    PremiumDueConsumer(ExecuteAutoDebitUseCase autoDebit, Traces traces) {
        this.autoDebit = autoDebit;
        this.traces = traces;
    }

    /** {@code idIsGroup = false}: group lấy từ {@code spring.kafka.consumer.group-id}, trùng {@code consumer_group} của inbox. */
    @KafkaListener(
            id = "premium-due-consumer",
            idIsGroup = false,
            topics = "${insurbank.kafka.topics.premium-due}",
            autoStartup = "${insurbank.kafka.listeners.auto-startup:true}")
    public void onPremiumDue(ConsumerRecord<String, PremiumDue> record) {
        PremiumDue event = record.value();
        if (event == null) {
            throw new InvalidMessageException(
                    "PremiumDue rỗng tại " + record.topic() + "-" + record.partition() + "@" + record.offset(), null);
        }
        // Giữ correlation_id của Policy suốt luồng; JdbcOutboxAdapter chép nó sang header của PaymentSucceeded/Failed
        String correlationId = header(record, CORRELATION_ID);
        try (MDC.MDCCloseable ignored =
                traces.correlate(correlationId != null ? correlationId : event.getEventId().toString())) {
            AutoDebitResult result = autoDebit.execute(toCommand(event));
            log.info("PremiumDue {} (kỳ {}, lần thu {}) → payment {} {}{}",
                    event.getEventId(), event.getPremiumScheduleId(), event.getCollectAttempt(),
                    result.paymentId(), result.status(), result.replayed() ? " (đã có từ trước)" : "");
        }
    }

    /** Lỗi dữ liệu của message bị gói thành {@link InvalidMessageException} để không bị retry vô ích. */
    static ExecuteAutoDebitCommand toCommand(PremiumDue event) {
        try {
            return ExecuteAutoDebitCommand.of(
                    event.getEventId(),
                    event.getPolicyId(),
                    event.getPremiumScheduleId(),
                    event.getInstallmentNo(),
                    event.getCollectAttempt(),
                    event.getCustomerRef(),
                    event.getDebitAccountRef(),
                    Money.of(event.getAmount(), event.getCurrency()));
        } catch (IllegalArgumentException | NullPointerException e) {
            // Không đưa cả message vào log/lỗi: có token tài khoản
            throw new InvalidMessageException("PremiumDue " + event.getEventId() + " không hợp lệ: " + e.getMessage(), e);
        }
    }

    private static String header(ConsumerRecord<?, ?> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null || header.value() == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
