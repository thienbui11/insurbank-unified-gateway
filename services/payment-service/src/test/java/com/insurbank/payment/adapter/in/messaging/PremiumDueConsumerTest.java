package com.insurbank.payment.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.insurbank.events.v1.PremiumDue;
import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.in.AutoDebitResult;
import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.PaymentStatus;
import com.insurbank.payment.infrastructure.messaging.InvalidMessageException;
import com.insurbank.payment.infrastructure.tracing.TracingHarness;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;

/** Consumer chỉ map message → command và gọi use case; không Spring, không Kafka. */
class PremiumDueConsumerTest {

    private static final UUID EVENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000901");
    private static final UUID POLICY_ID = UUID.fromString("0193f000-0000-7000-8000-000000000101");
    private static final UUID SCHEDULE_ID = UUID.fromString("0193f000-0000-7000-8000-000000000201");
    private static final String TOPIC = "insurbank.policy.premium-due.v1";

    private final ExecuteAutoDebitUseCase useCase = mock(ExecuteAutoDebitUseCase.class);
    private final PremiumDueConsumer consumer = new PremiumDueConsumer(useCase, TracingHarness.broken());

    @Test
    void mapsEveryContractFieldToCommand() {
        ExecuteAutoDebitCommand command = PremiumDueConsumer.toCommand(event(3, 2));

        assertThat(command.eventId()).isEqualTo(EVENT_ID);
        assertThat(command.policyId()).isEqualTo(POLICY_ID);
        assertThat(command.premiumScheduleId()).isEqualTo(SCHEDULE_ID);
        assertThat(command.collectAttempt()).isEqualTo(2);
        assertThat(command.charge().installmentNo()).isEqualTo(3);
        assertThat(command.charge().customerRef()).isEqualTo("CUS-00187");
        assertThat(command.charge().debitAccountRef()).isEqualTo("ACCTKN-00187-01");
        assertThat(command.charge().amount()).isEqualTo(Money.of("1250000.00", "VND"));
        assertThat(command.idempotencyKey()).isEqualTo("autodebit:" + SCHEDULE_ID + ":2");
    }

    @Test
    void invalidDataBecomesInvalidMessageExceptionSoItGoesToDltInsteadOfRetrying() {
        assertThatThrownBy(() -> PremiumDueConsumer.toCommand(event(0, 1)))
                .isInstanceOf(InvalidMessageException.class)
                .hasMessageContaining(EVENT_ID.toString())
                .hasCauseInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void callsUseCaseWithCorrelationIdFromHeaderInMdc() {
        AtomicReference<String> correlationSeen = new AtomicReference<>();
        when(useCase.execute(any())).thenAnswer(inv -> {
            correlationSeen.set(MDC.get("correlation_id"));
            return new AutoDebitResult(UUID.randomUUID(), PaymentStatus.SUCCEEDED, "MCB-1", null, false);
        });
        ConsumerRecord<String, PremiumDue> record = record(event(3, 1));
        record.headers().add("correlation_id", "corr-123".getBytes(StandardCharsets.UTF_8));

        consumer.onPremiumDue(record);

        ArgumentCaptor<ExecuteAutoDebitCommand> captor = ArgumentCaptor.forClass(ExecuteAutoDebitCommand.class);
        verify(useCase).execute(captor.capture());
        assertThat(captor.getValue().eventId()).isEqualTo(EVENT_ID);
        assertThat(correlationSeen.get()).isEqualTo("corr-123");
        assertThat(MDC.get("correlation_id")).as("dọn MDC sau khi xử lý").isNull();
    }

    @Test
    void usesEventIdAsCorrelationIdWhenHeaderIsMissing() {
        AtomicReference<String> correlationSeen = new AtomicReference<>();
        when(useCase.execute(any())).thenAnswer(inv -> {
            correlationSeen.set(MDC.get("correlation_id"));
            return new AutoDebitResult(UUID.randomUUID(), PaymentStatus.FAILED, null, "INSUFFICIENT_FUNDS", false);
        });

        consumer.onPremiumDue(record(event(3, 1)));

        assertThat(correlationSeen.get()).isEqualTo(EVENT_ID.toString());
    }

    @Test
    void nullValueIsInvalidMessage() {
        assertThatThrownBy(() -> consumer.onPremiumDue(record(null))).isInstanceOf(InvalidMessageException.class);
        verify(useCase, never()).execute(any());
    }

    private static ConsumerRecord<String, PremiumDue> record(PremiumDue event) {
        return new ConsumerRecord<>(TOPIC, 0, 42L, POLICY_ID.toString(), event);
    }

    private static PremiumDue event(int installmentNo, int collectAttempt) {
        return PremiumDue.newBuilder()
                .setEventId(EVENT_ID)
                .setOccurredAt(Instant.parse("2026-11-15T00:00:00Z"))
                .setPolicyId(POLICY_ID)
                .setPolicyNumber("POL-2026-000187")
                .setPremiumScheduleId(SCHEDULE_ID)
                .setInstallmentNo(installmentNo)
                .setDueDate(LocalDate.parse("2026-11-15"))
                .setAmount(new BigDecimal("1250000.00"))
                .setCurrency("VND")
                .setCustomerRef("CUS-00187")
                .setDebitAccountRef("ACCTKN-00187-01")
                .setCollectAttempt(collectAttempt)
                .build();
    }
}
