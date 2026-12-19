package com.insurbank.payment.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.events.v1.ClaimApproved;
import com.insurbank.payment.infrastructure.messaging.InvalidMessageException;
import com.insurbank.payment.support.AbstractKafkaIT;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Luồng chi bồi thường qua Kafka thật: Policy phát {@code ClaimApproved} → consumer → use case → ngân hàng giả lập.
 * Sự kiện sai hợp đồng vào DLT, không chi tiền.
 */
class ClaimApprovedConsumerIT extends AbstractKafkaIT {

    @Test
    @DisplayName("ClaimApproved bị phát 3 lần → ghi có 1 lần, inbox 1 dòng, lệnh chi SUCCEEDED")
    void claimApprovedIsPaidOnce() {
        String account = openAccount("0", "ACTIVE");
        ClaimApproved event = claimApproved(account, 12);

        for (int i = 0; i < 3; i++) {
            publishClaimApproved(event); // relay của Policy gửi lặp cùng một outbox row
        }
        awaitConsumerCaughtUp(CLAIM_APPROVED);

        assertThat(jdbc.queryForObject(
                        "SELECT status FROM payment.disbursement WHERE claim_id = ?", String.class, event.getClaimId()))
                .isEqualTo("SUCCEEDED");
        assertThat(balanceOf(account)).as("ghi có đúng một lần").isEqualByComparingTo("8000000");
        assertThat(count("SELECT count(*) FROM mock_core_bank.credit_request cr JOIN payment.disbursement d"
                                + " ON d.id = cr.external_ref WHERE d.claim_id = ?",
                        event.getClaimId()))
                .isEqualTo(1);
        assertThat(count(
                        "SELECT count(*) FROM payment.processed_event WHERE consumer_group = ? AND event_id = ?",
                        CONSUMER_GROUP,
                        event.getEventId()))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT source_event_id FROM payment.disbursement WHERE claim_id = ?",
                        UUID.class,
                        event.getClaimId()))
                .isEqualTo(event.getEventId());
    }

    @Test
    @DisplayName("ClaimApproved có Fraud Score từ ngưỡng SIU → DLT ngay, không tạo lệnh chi, không ghi có")
    void siuLevelClaimGoesToDeadLetterTopic() {
        String account = openAccount("0", "ACTIVE");
        ClaimApproved invalid = claimApproved(account, 75);

        publishClaimApproved(invalid);

        ConsumerRecord<String, byte[]> dead = awaitRecord(
                CLAIM_APPROVED_DLT, new ByteArrayDeserializer(), r -> invalid.getPolicyId().toString().equals(r.key()));
        assertThat(anyHeaderContains(dead, InvalidMessageException.class.getSimpleName())).isTrue();
        awaitConsumerCaughtUp(CLAIM_APPROVED);
        assertThat(count("SELECT count(*) FROM payment.disbursement WHERE claim_id = ?", invalid.getClaimId()))
                .isZero();
        assertThat(balanceOf(account)).isEqualByComparingTo("0");
    }

    private static ClaimApproved claimApproved(String payoutAccountRef, int fraudScore) {
        return ClaimApproved.newBuilder()
                .setEventId(UUID.randomUUID())
                .setOccurredAt(Instant.now())
                .setClaimId("CLM-IT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase())
                .setPolicyId(UUID.randomUUID())
                .setPolicyNumber("POL-IT-0107")
                .setCustomerRef("CUS-IT")
                .setPayoutAccountRef(payoutAccountRef)
                .setClaimedAmount(new BigDecimal("15000000.00"))
                .setApprovedAmount(new BigDecimal("8000000.00"))
                .setCurrency("VND")
                .setDecision("PARTIAL")
                .setCitedClauses(List.of("SK-4.1", "SK-4.2"))
                .setFraudScore(fraudScore)
                .setAssessmentId(UUID.randomUUID())
                .setApprovedBy("system:auto")
                .setApprovedAt(Instant.now())
                .build();
    }
}
