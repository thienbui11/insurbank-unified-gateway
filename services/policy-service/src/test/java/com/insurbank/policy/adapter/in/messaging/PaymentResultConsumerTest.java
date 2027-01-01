package com.insurbank.policy.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.insurbank.events.v1.PaymentFailed;
import com.insurbank.events.v1.PaymentSucceeded;
import com.insurbank.policy.application.command.RecordPaymentFailedCommand;
import com.insurbank.policy.application.command.RecordPaymentSucceededCommand;
import com.insurbank.policy.application.port.in.PaymentResultOutcome;
import com.insurbank.policy.application.port.in.RecordPaymentResultUseCase;
import com.insurbank.policy.infrastructure.messaging.InvalidMessageException;
import com.insurbank.policy.infrastructure.tracing.TracingHarness;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PaymentResultConsumerTest {

    private static final Instant AT = Instant.parse("2026-11-15T01:00:05Z");

    private final RecordPaymentResultUseCase useCase = mock(RecordPaymentResultUseCase.class);
    private final MeterRegistry meters = new SimpleMeterRegistry();
    private final PaymentResultConsumer consumer = new PaymentResultConsumer(useCase, meters, TracingHarness.broken());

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
    @DisplayName("Mọi kết quả có mặt với giá trị 0 ngay khi khởi động, nhãn attention theo needsAttention()")
    void shouldRegisterEveryResultAtZero() {
        assertThat(results()).hasSize(2 * PaymentResultOutcome.values().length).allSatisfy(counter -> {
            assertThat(counter.count()).isZero();
            boolean needsAttention = PaymentResultOutcome.valueOf(counter.getId().getTag("outcome")).needsAttention();
            assertThat(counter.getId().getTag("attention")).isEqualTo(String.valueOf(needsAttention));
        });
    }

    @Test
    @DisplayName("Khách bị trừ hai lần: đếm vào đúng một counter, là counter cần người xử lý")
    void shouldCountDoublePaymentAsAttention() {
        when(useCase.recordSucceeded(any())).thenReturn(PaymentResultOutcome.DOUBLE_PAYMENT_DETECTED);

        consumer.onPaymentSucceeded(new ConsumerRecord<>("insurbank.payment.succeeded.v1", 0, 0, "key", succeeded().build()));

        assertThat(results()).filteredOn(counter -> counter.count() > 0).singleElement().satisfies(counter -> {
            assertThat(counter.count()).isEqualTo(1);
            assertThat(counter.getId().getTag("event")).isEqualTo("PaymentSucceeded");
            assertThat(counter.getId().getTag("outcome")).isEqualTo("DOUBLE_PAYMENT_DETECTED");
            assertThat(counter.getId().getTag("attention")).isEqualTo("true");
        });
    }

    private Collection<Counter> results() {
        return meters.find("policy.payment.results").counters();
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
