package com.insurbank.policy.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.events.v1.PaymentFailed;
import com.insurbank.events.v1.PaymentSucceeded;
import com.insurbank.policy.application.command.RecordPaymentFailedCommand;
import com.insurbank.policy.application.command.RecordPaymentSucceededCommand;
import com.insurbank.policy.infrastructure.messaging.InvalidMessageException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class PaymentResultConsumerTest {

    private static final Instant AT = Instant.parse("2026-11-15T01:00:05Z");

    private static PaymentSucceeded.Builder succeeded() {
        return PaymentSucceeded.newBuilder()
                .setEventId(UUID.randomUUID())
                .setOccurredAt(AT)
                .setPaymentId(UUID.randomUUID())
                .setPolicyId(UUID.randomUUID())
                .setPremiumScheduleId(UUID.randomUUID())
                .setInstallmentNo(9)
                .setCustomerRef("CUS-00187")
                .setAmount(new BigDecimal("500000.00"))
                .setCurrency("VND")
                .setChannel("MANUAL_API")
                .setBankReference("BANK-1")
                .setCompletedAt(AT);
    }

    @Test
    void shouldMapPaymentSucceededToCommand() {
        PaymentSucceeded event = succeeded().build();

        RecordPaymentSucceededCommand command = PaymentResultConsumer.toCommand(event);

        assertThat(command.eventId()).isEqualTo(event.getEventId());
        assertThat(command.premiumScheduleId()).isEqualTo(event.getPremiumScheduleId());
        assertThat(command.amount().amount()).isEqualByComparingTo("500000");
        assertThat(command.amount().currencyCode()).isEqualTo("VND");
        assertThat(command.channel()).isEqualTo("MANUAL_API");
        assertThat(command.completedAt()).isEqualTo(AT);
    }

    @Test
    void shouldMapPaymentFailedIncludingRetryableFlag() {
        PaymentFailed event = PaymentFailed.newBuilder()
                .setEventId(UUID.randomUUID())
                .setOccurredAt(AT)
                .setPaymentId(UUID.randomUUID())
                .setPolicyId(UUID.randomUUID())
                .setPremiumScheduleId(UUID.randomUUID())
                .setInstallmentNo(9)
                .setCustomerRef("CUS-00187")
                .setAmount(new BigDecimal("500000.00"))
                .setCurrency("VND")
                .setChannel("AUTO_DEBIT")
                .setFailureCode("ACCOUNT_CLOSED")
                .setFailureMessage(null)
                .setRetryable(false)
                .setCompletedAt(AT)
                .build();

        RecordPaymentFailedCommand command = PaymentResultConsumer.toCommand(event);

        assertThat(command.retryable()).isFalse();
        assertThat(command.failureCode()).isEqualTo("ACCOUNT_CLOSED");
    }

    @Test
    void shouldRejectInvalidDataAsInvalidMessageSoItGoesToDlt() {
        assertThatThrownBy(() -> PaymentResultConsumer.toCommand(succeeded().setCurrency("XX").build()))
                .isInstanceOf(InvalidMessageException.class);
        assertThatThrownBy(() -> PaymentResultConsumer.toCommand(succeeded().setInstallmentNo(0).build()))
                .isInstanceOf(InvalidMessageException.class);
    }
}
