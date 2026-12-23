package com.insurbank.payment.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.insurbank.events.v1.PaymentSucceeded;
import com.insurbank.events.v1.PremiumDue;
import com.insurbank.payment.infrastructure.messaging.InvalidMessageException;
import com.insurbank.payment.infrastructure.outbox.OutboxRelay;
import com.insurbank.payment.support.AbstractKafkaIT;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;

/**
 * Luồng thu phí qua Kafka thật: Policy phát {@code PremiumDue} → consumer → use case → outbox → relay →
 * {@code PaymentSucceeded} trên Kafka. Message hỏng vào DLT, không làm kẹt partition.
 */
class PremiumDueConsumerIT extends AbstractKafkaIT {

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private KafkaListenerEndpointRegistry listeners;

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
    @DisplayName("PremiumDue bị phát 3 lần → trừ tiền 1 lần, inbox 1 dòng; relay phát PaymentSucceeded giữ correlation_id")
    void premiumDueIsCollectedOnceAndResultIsPublished() {
        String account = openAccount("1000000", "ACTIVE");
        PremiumDue event = premiumDue(account, 1);
        String correlationId = "corr-" + event.getEventId();

        for (int i = 0; i < 3; i++) {
            publishPremiumDue(event, correlationId); // Policy relay gửi lặp cùng một outbox row
        }
        awaitConsumerCaughtUp(PREMIUM_DUE);

        UUID scheduleId = event.getPremiumScheduleId();
        assertThat(count("SELECT count(*) FROM payment.payment WHERE premium_schedule_id = ?", scheduleId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM payment.payment WHERE premium_schedule_id = ?", String.class, scheduleId))
                .isEqualTo("SUCCEEDED");
        assertThat(balanceOf(account)).as("trừ đúng một lần").isEqualByComparingTo("750000");
        assertThat(count(
                        "SELECT count(*) FROM payment.processed_event WHERE consumer_group = ? AND event_id = ?",
                        CONSUMER_GROUP,
                        event.getEventId()))
                .isEqualTo(1);

        UUID paymentId = jdbc.queryForObject(
                "SELECT id FROM payment.payment WHERE premium_schedule_id = ?", UUID.class, scheduleId);
        UUID outboxId = jdbc.queryForObject(
                "SELECT id FROM payment.outbox_event WHERE payload ->> 'paymentId' = ?", UUID.class, paymentId.toString());

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            relay.relayPending();
            assertThat(jdbc.queryForObject(
                            "SELECT status FROM payment.outbox_event WHERE id = ?", String.class, outboxId))
                    .isEqualTo("SENT");
        });

        ConsumerRecord<String, Object> published = awaitRecord(
                PAYMENT_SUCCEEDED, avroDeserializer(), r -> outboxId.toString().equals(header(r, "event_id")));
        assertThat(published.key()).as("key = policyId").isEqualTo(event.getPolicyId().toString());
        assertThat(header(published, "correlation_id")).as("correlation_id đi xuyên hai service").isEqualTo(correlationId);
        assertThat(published.value()).isInstanceOfSatisfying(PaymentSucceeded.class, s -> {
            assertThat(s.getEventId()).isEqualTo(outboxId);
            assertThat(s.getPaymentId()).isEqualTo(paymentId);
            assertThat(s.getPremiumScheduleId()).isEqualTo(scheduleId);
            assertThat(s.getAmount()).isEqualByComparingTo("250000.00");
            assertThat(s.getChannel()).isEqualTo("AUTO_DEBIT");
        });
    }

    @Test
    @DisplayName("PremiumDue dữ liệu sai (installmentNo = 0) → DLT ngay, không retry, không tạo payment")
    void invalidPremiumDueGoesToDeadLetterTopic() {
        PremiumDue invalid = PremiumDue.newBuilder(premiumDue("ACCTKN-IT-NONE", 1)).setInstallmentNo(0).build();

        publishPremiumDue(invalid, null);

        ConsumerRecord<String, byte[]> dead = awaitRecord(
                PREMIUM_DUE_DLT, new ByteArrayDeserializer(), r -> invalid.getPolicyId().toString().equals(r.key()));
        assertThat(anyHeaderContains(dead, InvalidMessageException.class.getSimpleName())).isTrue();
        awaitConsumerCaughtUp(PREMIUM_DUE);
        assertThat(count(
                        "SELECT count(*) FROM payment.payment WHERE premium_schedule_id = ?",
                        invalid.getPremiumScheduleId()))
                .isZero();
    }

    @Test
    @DisplayName("Message không phải Avro → DLT với nguyên byte gốc, partition không bị kẹt")
    void undeserializableMessageGoesToDeadLetterTopicAsRawBytes() {
        String key = "garbage-" + UUID.randomUUID();
        byte[] garbage = "not-avro".getBytes(StandardCharsets.UTF_8);

        publishRaw(PREMIUM_DUE, key, garbage);

        ConsumerRecord<String, byte[]> dead =
                awaitRecord(PREMIUM_DUE_DLT, new ByteArrayDeserializer(), r -> key.equals(r.key()));
        assertThat(dead.value()).isEqualTo(garbage);
        awaitConsumerCaughtUp(PREMIUM_DUE);
    }

    private static PremiumDue premiumDue(String accountRef, int collectAttempt) {
        return PremiumDue.newBuilder()
                .setEventId(UUID.randomUUID())
                .setOccurredAt(Instant.now())
                .setPolicyId(UUID.randomUUID())
                .setPolicyNumber("POL-IT-0001")
                .setPremiumScheduleId(UUID.randomUUID())
                .setInstallmentNo(1)
                .setDueDate(LocalDate.now())
                .setAmount(new BigDecimal("250000.00"))
                .setCurrency("VND")
                .setCustomerRef("CUS-IT")
                .setDebitAccountRef(accountRef)
                .setCollectAttempt(collectAttempt)
                .build();
    }
}
