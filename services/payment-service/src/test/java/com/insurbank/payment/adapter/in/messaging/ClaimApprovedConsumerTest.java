package com.insurbank.payment.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.insurbank.events.v1.ClaimApproved;
import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementResult;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.infrastructure.messaging.InvalidMessageException;
import com.insurbank.payment.infrastructure.tracing.TracingHarness;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Consumer chỉ map message → command và gọi use case; không Spring, không Kafka. */
class ClaimApprovedConsumerTest {

    private static final UUID EVENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000911");
    private static final UUID POLICY_ID = UUID.fromString("0193f000-0000-7000-8000-000000000107");
    private static final String TOPIC = "insurbank.claim.approved.v1";

    private final ExecuteDisbursementUseCase useCase = mock(ExecuteDisbursementUseCase.class);
    private final ClaimApprovedConsumer consumer = new ClaimApprovedConsumer(useCase, TracingHarness.broken());

    static ClaimApproved event(String decision, int fraudScore, String approvedAmount) {
        return ClaimApproved.newBuilder()
                .setEventId(EVENT_ID)
                .setOccurredAt(Instant.parse("2026-12-19T02:00:00Z"))
                .setClaimId("CLM-2026-1102")
                .setPolicyId(POLICY_ID)
                .setPolicyNumber("POL-HG-0107")
                .setCustomerRef("CUS-00107")
                .setPayoutAccountRef("ACCTKN-00107-01")
                .setClaimedAmount(new BigDecimal("15000000.00"))
                .setApprovedAmount(new BigDecimal(approvedAmount))
                .setCurrency("VND")
                .setDecision(decision)
                .setCitedClauses(List.of("SK-4.1"))
                .setFraudScore(fraudScore)
                .setAssessmentId(null)
                .setApprovedBy("system:auto")
                .setApprovedAt(Instant.parse("2026-12-19T02:00:00Z"))
                .build();
    }

    @Test
    @DisplayName("Map đủ trường: chi đúng approvedAmount (con số Java đã chốt), không phải claimedAmount")
    void mapsContractFieldsToCommand() {
        ExecuteDisbursementCommand command = ClaimApprovedConsumer.toCommand(event("PARTIAL", 12, "8000000.00"));

        assertThat(command.eventId()).isEqualTo(EVENT_ID);
        assertThat(command.payout().claimId()).isEqualTo("CLM-2026-1102");
        assertThat(command.payout().policyId()).isEqualTo(POLICY_ID);
        assertThat(command.payout().payoutAccountRef()).isEqualTo("ACCTKN-00107-01");
        assertThat(command.payout().amount()).isEqualTo(Money.of("8000000.00", "VND"));
        assertThat(command.idempotencyKey()).isEqualTo("claim:CLM-2026-1102");
    }

    @Test
    @DisplayName("Sự kiện không đủ điều kiện chi (SIU, REJECT, số tiền 0) → InvalidMessageException để vào DLT")
    void nonPayableEventsBecomeInvalidMessage() {
        assertThatThrownBy(() -> ClaimApprovedConsumer.toCommand(event("APPROVE", 70, "1000.00")))
                .isInstanceOf(InvalidMessageException.class)
                .hasMessageContaining(EVENT_ID.toString())
                .hasMessageNotContaining("ACCTKN");
        assertThatThrownBy(() -> ClaimApprovedConsumer.toCommand(event("REJECT", 10, "1000.00")))
                .isInstanceOf(InvalidMessageException.class);
        assertThatThrownBy(() -> ClaimApprovedConsumer.toCommand(event("APPROVE", 10, "0.00")))
                .isInstanceOf(InvalidMessageException.class);
    }

    @Test
    @DisplayName("Message hợp lệ → gọi use case; message lỗi → không gọi use case")
    void callsUseCaseOnlyForValidMessages() {
        when(useCase.execute(any())).thenReturn(
                new DisbursementResult(UUID.randomUUID(), DisbursementStatus.SUCCEEDED, "MCB-1", null, false));

        consumer.onClaimApproved(new ConsumerRecord<>(TOPIC, 0, 0L, POLICY_ID.toString(), event("APPROVE", 5, "1.00")));
        verify(useCase).execute(any());

        ExecuteDisbursementUseCase untouched = mock(ExecuteDisbursementUseCase.class);
        ClaimApprovedConsumer strict = new ClaimApprovedConsumer(untouched, TracingHarness.broken());
        assertThatThrownBy(() -> strict.onClaimApproved(
                        new ConsumerRecord<>(TOPIC, 0, 1L, POLICY_ID.toString(), event("APPROVE", 60, "1.00"))))
                .isInstanceOf(InvalidMessageException.class);
        assertThatThrownBy(() -> strict.onClaimApproved(new ConsumerRecord<>(TOPIC, 0, 2L, "k", null)))
                .isInstanceOf(InvalidMessageException.class);
        verify(untouched, never()).execute(any());
    }
}
