package com.insurbank.payment.infrastructure.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.insurbank.events.v1.PaymentSucceeded;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.support.AbstractKafkaIT;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;

/** OutboxRelay với PostgreSQL và Kafka thật (ADR-0005). */
class OutboxRelayIT extends AbstractKafkaIT {

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private OutboxPort outbox;

    @Autowired
    private TransactionTemplate tx;

    @Test
    @DisplayName("3 relay chạy song song (FOR UPDATE SKIP LOCKED): mỗi sự kiện lên Kafka đúng 1 lần, tất cả SENT")
    void concurrentRelaysPublishEachEventExactlyOnce() throws Exception {
        UUID policyId = UUID.randomUUID();
        List<UUID> eventIds = new ArrayList<>();
        tx.executeWithoutResult(s -> {
            for (int i = 0; i < 25; i++) {
                UUID eventId = UUID.randomUUID();
                eventIds.add(eventId);
                outbox.append(succeeded(eventId, policyId));
            }
        });

        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> relays = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(3)) {
            for (int i = 0; i < 3; i++) {
                relays.add(pool.submit(() -> {
                    start.await();
                    for (int round = 0; round < 5; round++) {
                        relay.relayPending();
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : relays) {
                f.get(60, TimeUnit.SECONDS);
            }
        }

        assertThat(jdbc.queryForList(
                        "SELECT status FROM payment.outbox_event WHERE aggregate_id = ?", String.class, policyId))
                .hasSize(25)
                .containsOnly("SENT");
        List<String> publishedEventIds = readAll(PAYMENT_SUCCEEDED, avroDeserializer()).stream()
                .filter(r -> policyId.toString().equals(r.key()))
                .map(r -> header(r, OutboxRelay.EVENT_ID_HEADER))
                .toList();
        assertThat(publishedEventIds)
                .as("không thiếu, không trùng")
                .containsExactlyInAnyOrderElementsOf(eventIds.stream().map(UUID::toString).toList());
    }

    @Test
    void publishedRecordIsAvroOfContractWithPolicyKeyAndEventIdHeader() {
        UUID policyId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        tx.executeWithoutResult(s -> outbox.append(succeeded(eventId, policyId)));

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            relay.relayPending();
            assertThat(statusOf(eventId)).isEqualTo("SENT");
        });

        ConsumerRecord<String, Object> record =
                awaitRecord(PAYMENT_SUCCEEDED, avroDeserializer(), r -> eventId.toString().equals(header(r, "event_id")));
        assertThat(record.key()).isEqualTo(policyId.toString());
        assertThat(record.value()).isInstanceOfSatisfying(PaymentSucceeded.class, s -> {
            assertThat(s.getEventId()).isEqualTo(eventId);
            assertThat(s.getPolicyId()).isEqualTo(policyId);
            assertThat(s.getAmount()).isEqualByComparingTo("250000.00");
            assertThat(s.getBankReference()).isEqualTo("MCB-IT");
        });
        assertThat(jdbc.queryForObject(
                        "SELECT sent_at IS NOT NULL AND attempts >= 1 AND last_error IS NULL"
                                + " FROM payment.outbox_event WHERE id = ?",
                        Boolean.class,
                        eventId))
                .isTrue();
    }

    @Test
    @DisplayName("Payload hỏng → FAILED (không gửi lại vô ích) và không chặn sự kiện hợp lệ phía sau")
    void malformedPayloadIsMarkedFailedWithoutBlockingQueue() {
        UUID policyId = UUID.randomUUID();
        UUID badId = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO payment.outbox_event (id, aggregate_type, aggregate_id, event_type, topic, payload, created_at)
                VALUES (?, 'Payment', ?, 'PaymentSucceeded', ?, '{"eventId": "thiếu gần hết field"}'::jsonb, ?)
                """,
                badId,
                policyId,
                PAYMENT_SUCCEEDED,
                Timestamp.from(Instant.now().minusSeconds(1)));
        UUID goodId = UUID.randomUUID();
        tx.executeWithoutResult(s -> outbox.append(succeeded(goodId, policyId)));

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            relay.relayPending();
            assertThat(statusOf(badId)).isEqualTo("FAILED");
            assertThat(statusOf(goodId)).isEqualTo("SENT");
        });
        assertThat(jdbc.queryForObject(
                        "SELECT last_error FROM payment.outbox_event WHERE id = ?", String.class, badId))
                .isNotBlank();
    }

    private String statusOf(UUID outboxId) {
        return jdbc.queryForObject("SELECT status FROM payment.outbox_event WHERE id = ?", String.class, outboxId);
    }

    private static com.insurbank.payment.domain.event.PaymentSucceeded succeeded(UUID eventId, UUID policyId) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        InstallmentCharge charge = new InstallmentCharge(
                policyId, UUID.randomUUID(), 1, "CUS-IT", "ACCTKN-IT-RELAY", Money.of("250000", "VND"));
        return new com.insurbank.payment.domain.event.PaymentSucceeded(
                eventId, now, UUID.randomUUID(), charge, PaymentChannel.AUTO_DEBIT, "MCB-IT", now);
    }
}
