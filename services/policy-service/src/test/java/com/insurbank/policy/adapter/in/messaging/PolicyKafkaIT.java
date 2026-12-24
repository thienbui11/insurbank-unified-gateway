package com.insurbank.policy.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.insurbank.events.v1.ClaimApproved;
import com.insurbank.events.v1.PaymentFailed;
import com.insurbank.events.v1.PaymentSucceeded;
import com.insurbank.events.v1.PremiumDue;
import com.insurbank.policy.application.command.ApproveClaimCommand;
import com.insurbank.policy.application.port.in.ApproveClaimResult;
import com.insurbank.policy.application.port.in.ApproveClaimUseCase;
import com.insurbank.policy.application.port.in.ScanDuePremiumsUseCase;
import com.insurbank.policy.domain.model.ApprovalChannel;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.ClaimDecision;
import com.insurbank.policy.domain.model.InvoiceFingerprint;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.RequestKey;
import com.insurbank.policy.infrastructure.outbox.OutboxRelay;
import com.insurbank.policy.support.AbstractKafkaIT;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;

/**
 * Policy ↔ Kafka đầu-cuối: outbox → PremiumDue, ClaimApproved (Avro) và PaymentSucceeded/Failed → kỳ phí, DLT cho
 * message hỏng.
 */
class PolicyKafkaIT extends AbstractKafkaIT {

    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));

    @Autowired
    ScanDuePremiumsUseCase scan;

    @Autowired
    OutboxRelay relay;

    @Autowired
    ApproveClaimUseCase approveClaim;

    @Autowired
    KafkaListenerEndpointRegistry listeners;

    private static PaymentSucceeded succeeded(UUID eventId, UUID policy, UUID schedule, String amount) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        return PaymentSucceeded.newBuilder()
                .setEventId(eventId)
                .setOccurredAt(now)
                .setPaymentId(UUID.randomUUID())
                .setPolicyId(policy)
                .setPremiumScheduleId(schedule)
                .setInstallmentNo(1)
                .setCustomerRef("CUS-IT")
                .setAmount(new BigDecimal(amount))
                .setCurrency("VND")
                .setChannel("AUTO_DEBIT")
                .setBankReference("BANK-IT-" + eventId)
                .setCompletedAt(now)
                .build();
    }

    @Test
    @DisplayName("Consumer Kafka chạy trên luồng thường: luồng ảo bị ghim trong Kafka client có thể làm đứng cả pod (Java 21)")
    void shouldRunKafkaListenersOnPlatformThreads() {
        assertThat(listeners.getListenerContainers()).isNotEmpty().allSatisfy(container -> assertThat(container
                        .getContainerProperties()
                        .getListenerTaskExecutor()
                        .submit(() -> Thread.currentThread().isVirtual())
                        .get())
                .as("luồng ảo ở listener %s", container.getListenerId())
                .isFalse());
    }

    @Test
    @DisplayName("Được giao partition là commit offset đầu ngay: chưa commit thì kafka-exporter không báo lag (ADR-0018)")
    void shouldCommitInitialOffsetOnEveryAssignedPartition() {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(committedOffsets().keySet())
                .containsAll(partitions(PAYMENT_SUCCEEDED))
                .containsAll(partitions(PAYMENT_FAILED)));
    }

    @Test
    @DisplayName("Kỳ đến hạn → outbox → Kafka: PremiumDue Avro đúng hợp đồng, key = policyId, header event_id")
    void shouldPublishPremiumDueThroughOutboxRelay() {
        UUID policy = insertPolicy("ACTIVE", 30);
        UUID schedule = insertSchedule(policy, 1, TODAY, "SCHEDULED", 0, Instant.now().minusSeconds(60));

        scan.publishDuePremiums();
        relay.relayPending();

        ConsumerRecord<String, Object> record = awaitRecord(PREMIUM_DUE, avroDeserializer(),
                r -> r.value() instanceof PremiumDue e && e.getPremiumScheduleId().equals(schedule));
        PremiumDue event = (PremiumDue) record.value();
        assertThat(record.key()).isEqualTo(policy.toString());
        assertThat(event.getPolicyId()).isEqualTo(policy);
        assertThat(event.getDueDate()).isEqualTo(TODAY);
        assertThat(event.getAmount()).isEqualByComparingTo(PREMIUM);
        assertThat(event.getCurrency()).isEqualTo("VND");
        assertThat(event.getCollectAttempt()).isEqualTo(1);
        assertThat(event.getDebitAccountRef()).isEqualTo("ACCTKN-IT-" + policy);
        assertThat(header(record, "event_id")).isEqualTo(event.getEventId().toString());
        assertThat(header(record, "correlation_id")).isNotBlank();
        assertThat(jdbc.queryForObject("SELECT status FROM policy.outbox_event WHERE id = ?", String.class,
                event.getEventId())).isEqualTo("SENT");
    }

    @Test
    @DisplayName("Duyệt claim E2 → outbox → Kafka: ClaimApproved đúng hợp đồng Avro, key = policyId, số tiền đã chốt")
    void shouldPublishClaimApprovedThroughOutboxRelay() {
        insertHealthBenefitLimits();
        UUID policy = insertPolicy("ACTIVE", 30);
        insertInpatientUsage(policy, "92000000");
        String claimId = "CLM-KAFKA-" + policy.toString().substring(0, 8).toUpperCase();
        Money proposed = Money.of("15000000", "VND");

        ApproveClaimResult result = approveClaim.approve(new ApproveClaimCommand(claimId, policy, Benefit.INPATIENT,
                LocalDate.of(2026, 11, 2), proposed, proposed, ClaimDecision.APPROVE, List.of("SK-4.1"), 0, null,
                InvoiceFingerprint.of("0319000233", "1C26TSM", claimId).orElseThrow(), ApprovalChannel.AUTO, "svc-claim-api", new RequestKey("claim-api", "kafka-" + policy, "c".repeat(64))));
        assertThat(result).isInstanceOf(ApproveClaimResult.Decided.class);
        relay.relayPending();

        ConsumerRecord<String, Object> record = awaitRecord(CLAIM_APPROVED, avroDeserializer(),
                r -> r.value() instanceof ClaimApproved e && e.getClaimId().equals(claimId));
        ClaimApproved event = (ClaimApproved) record.value();
        assertThat(record.key()).isEqualTo(policy.toString());
        assertThat(event.getPolicyId()).isEqualTo(policy);
        assertThat(event.getApprovedAmount()).isEqualByComparingTo("8000000");
        assertThat(event.getClaimedAmount()).isEqualByComparingTo("15000000");
        assertThat(event.getDecision()).isEqualTo("PARTIAL");
        assertThat(event.getCitedClauses()).containsExactly("SK-4.1");
        assertThat(event.getPayoutAccountRef()).isEqualTo("ACCTKN-IT-" + policy);
        assertThat(event.getApprovedBy()).isEqualTo("system:auto");
        assertThat(header(record, "event_id")).isEqualTo(event.getEventId().toString());
        assertThat(jdbc.queryForObject("SELECT status FROM policy.outbox_event WHERE id = ?", String.class,
                event.getEventId())).isEqualTo("SENT");
    }

    @Test
    @DisplayName("PaymentSucceeded giao hai lần → kỳ PAID, inbox ghi đúng một lần")
    void shouldMarkInstallmentPaidFromKafkaOnce() {
        UUID policy = insertPolicy("ACTIVE", 30);
        UUID schedule = insertSchedule(policy, 1, TODAY, "COLLECTING", 1, null);
        UUID eventId = UUID.randomUUID();
        PaymentSucceeded event = succeeded(eventId, policy, schedule, PREMIUM);

        publish(PAYMENT_SUCCEEDED, policy.toString(), event, eventId.toString());
        publish(PAYMENT_SUCCEEDED, policy.toString(), event, eventId.toString());

        await().atMost(Duration.ofSeconds(60)).until(() -> "PAID".equals(scheduleStatus(schedule)));
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(10)).until(() ->
                count("SELECT count(*) FROM policy.processed_event WHERE event_id = ?", eventId) == 1);
        assertThat(jdbc.queryForObject("SELECT version FROM policy.premium_schedule WHERE id = ?", Long.class, schedule))
                .isEqualTo(1L);
    }

    @Test
    @DisplayName("PaymentFailed → kỳ OVERDUE có lịch thu lại, hợp đồng GRACE")
    void shouldMarkOverdueFromKafka() {
        UUID policy = insertPolicy("ACTIVE", 30);
        UUID schedule = insertSchedule(policy, 1, TODAY, "COLLECTING", 1, null);
        UUID eventId = UUID.randomUUID();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        PaymentFailed event = PaymentFailed.newBuilder()
                .setEventId(eventId)
                .setOccurredAt(now)
                .setPaymentId(UUID.randomUUID())
                .setPolicyId(policy)
                .setPremiumScheduleId(schedule)
                .setInstallmentNo(1)
                .setCustomerRef("CUS-IT")
                .setAmount(new BigDecimal(PREMIUM))
                .setCurrency("VND")
                .setChannel("AUTO_DEBIT")
                .setFailureCode("INSUFFICIENT_FUNDS")
                .setFailureMessage(null)
                .setRetryable(true)
                .setCompletedAt(now)
                .build();

        publish(PAYMENT_FAILED, policy.toString(), event, eventId.toString());

        await().atMost(Duration.ofSeconds(60)).until(() -> "OVERDUE".equals(scheduleStatus(schedule)));
        assertThat(policyStatus(policy)).isEqualTo("GRACE");
        assertThat(jdbc.queryForObject("SELECT next_attempt_at IS NOT NULL FROM policy.premium_schedule WHERE id = ?",
                Boolean.class, schedule)).isTrue();
    }

    @Test
    @DisplayName("Sự kiện không khớp kỳ phí → DLT, không retry vô hạn, partition không bị kẹt")
    void shouldSendInconsistentEventToDltAndKeepConsuming() {
        UUID policy = insertPolicy("ACTIVE", 30);
        UUID schedule = insertSchedule(policy, 1, TODAY, "COLLECTING", 1, null);
        UUID badEventId = UUID.randomUUID();
        publish(PAYMENT_SUCCEEDED, policy.toString(), succeeded(badEventId, policy, UUID.randomUUID(), PREMIUM),
                badEventId.toString());
        UUID goodEventId = UUID.randomUUID();
        publish(PAYMENT_SUCCEEDED, policy.toString(), succeeded(goodEventId, policy, schedule, PREMIUM),
                goodEventId.toString());

        ConsumerRecord<String, Object> dead = awaitRecord(PAYMENT_SUCCEEDED + DLT, avroDeserializer(),
                r -> r.value() instanceof PaymentSucceeded e && e.getEventId().equals(badEventId));
        assertThat(header(dead, "kafka_dlt-exception-cause-fqcn")).contains("InconsistentPaymentResultException");
        assertThat(header(dead, "kafka_dlt-original-consumer-group")).isEqualTo("policy-service");
        // Message sau cùng partition (cùng key) vẫn được xử lý
        await().atMost(Duration.ofSeconds(60)).until(() -> "PAID".equals(scheduleStatus(schedule)));
    }

    @Test
    @DisplayName("Byte không phải Avro → DLT nguyên byte gốc")
    void shouldSendUndeserializableMessageToDlt() {
        String key = "poison-" + UUID.randomUUID();
        publishRaw(PAYMENT_FAILED, key, "not avro".getBytes());

        ConsumerRecord<String, byte[]> dead =
                awaitRecord(PAYMENT_FAILED + DLT, new ByteArrayDeserializer(), r -> key.equals(r.key()));
        assertThat(new String(dead.value())).isEqualTo("not avro");
    }
}
