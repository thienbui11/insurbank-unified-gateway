package com.insurbank.payment.adapter.in.messaging;

import com.insurbank.events.v1.ClaimApproved;
import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementResult;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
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
 * Nhận {@code ClaimApproved} (topic {@code insurbank.claim.approved.v1}, key = policyId) và chi tiền bồi thường.
 *
 * <p>Chỉ map message → command → gọi use case, giống {@code PremiumDueConsumer}. Inbox và chống chi trùng nằm trong
 * use case; offset chỉ commit sau khi use case trả về. Sự kiện sai hợp đồng (quyết định không được chi, Fraud Score
 * từ ngưỡng SIU, số tiền không dương) thành {@link InvalidMessageException} → DLT, không retry.
 */
@Component
class ClaimApprovedConsumer {

    static final String CORRELATION_ID = "correlation_id";

    private static final Logger log = LoggerFactory.getLogger(ClaimApprovedConsumer.class);

    private final ExecuteDisbursementUseCase disbursement;
    private final Traces traces;

    ClaimApprovedConsumer(ExecuteDisbursementUseCase disbursement, Traces traces) {
        this.disbursement = disbursement;
        this.traces = traces;
    }

    /** Cùng group {@code spring.kafka.consumer.group-id} với PremiumDueConsumer, cùng {@code consumer_group} inbox. */
    @KafkaListener(
            id = "claim-approved-consumer",
            idIsGroup = false,
            topics = "${insurbank.kafka.topics.claim-approved}",
            autoStartup = "${insurbank.kafka.listeners.auto-startup:true}")
    public void onClaimApproved(ConsumerRecord<String, ClaimApproved> record) {
        ClaimApproved event = record.value();
        if (event == null) {
            throw new InvalidMessageException(
                    "ClaimApproved rỗng tại " + record.topic() + "-" + record.partition() + "@" + record.offset(),
                    null);
        }
        String correlationId = header(record, CORRELATION_ID);
        String mdcValue = correlationId != null ? correlationId : event.getEventId().toString();
        try (MDC.MDCCloseable ignored = traces.correlate(mdcValue)) {
            DisbursementResult result = disbursement.execute(toCommand(event));
            log.info("ClaimApproved {} (claim {}) → lệnh chi {} {}{}",
                    event.getEventId(), event.getClaimId(), result.disbursementId(), result.status(),
                    result.replayed() ? " (đã có từ trước)" : "");
        }
    }

    /** Lỗi dữ liệu của message bị gói thành {@link InvalidMessageException} để không bị retry vô ích. */
    static ExecuteDisbursementCommand toCommand(ClaimApproved event) {
        try {
            return ExecuteDisbursementCommand.ofApprovedClaim(
                    event.getEventId(),
                    event.getClaimId(),
                    event.getPolicyId(),
                    event.getPayoutAccountRef(),
                    Money.of(event.getApprovedAmount(), event.getCurrency()),
                    event.getDecision(),
                    event.getFraudScore());
        } catch (IllegalArgumentException | NullPointerException e) {
            // Không đưa cả message vào log/lỗi: có token tài khoản nhận tiền
            throw new InvalidMessageException(
                    "ClaimApproved " + event.getEventId() + " không hợp lệ: " + e.getMessage(), e);
        }
    }

    private static String header(ConsumerRecord<?, ?> record, String name) {
        Header header = record.headers().lastHeader(name);
        return header == null || header.value() == null ? null : new String(header.value(), StandardCharsets.UTF_8);
    }
}
