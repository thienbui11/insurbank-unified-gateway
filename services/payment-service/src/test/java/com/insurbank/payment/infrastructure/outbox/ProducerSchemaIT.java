package com.insurbank.payment.infrastructure.outbox;

import static com.insurbank.payment.support.EventContracts.contract;
import static com.insurbank.payment.support.EventContracts.withOptionalFieldAtEnd;
import static com.insurbank.payment.support.KafkaWithSchemaRegistry.schemaId;
import static com.insurbank.payment.support.KafkaWithSchemaRegistry.subject;
import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.events.v1.PaymentFailed;
import com.insurbank.events.v1.PaymentSucceeded;
import com.insurbank.events.v1.PremiumDue;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.support.AbstractPaymentIT;
import com.insurbank.payment.support.KafkaWithSchemaRegistry;
import io.confluent.kafka.schemaregistry.avro.AvroSchema;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Service gửi sự kiện bằng schema của chính nó, không phải bản mới nhất trên Schema Registry (ADR-0020).
 *
 * <p>Registry thật, và đã có bản mới hơn của hợp đồng <b>trước khi</b> Spring khởi động: đúng tình huống pod bản cũ khởi
 * động sau khi bản mới đã đăng ký (tăng số pod, rollback).
 */
@DirtiesContext // Kafka riêng: đóng context để consumer không chạy tiếp trong lúc các IT khác chạy
class ProducerSchemaIT extends AbstractPaymentIT {

    private static final String PREMIUM_DUE = "insurbank.policy.premium-due.v1";
    private static final String PREMIUM_DUE_DLT = PREMIUM_DUE + ".DLT";
    private static final String CLAIM_APPROVED = "insurbank.claim.approved.v1";
    private static final String PAYMENT_SUCCEEDED = "insurbank.payment.succeeded.v1";
    private static final String PAYMENT_FAILED = "insurbank.payment.failed.v1";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private static final KafkaWithSchemaRegistry KAFKA = KafkaWithSchemaRegistry.start(
            PREMIUM_DUE, PREMIUM_DUE_DLT, CLAIM_APPROVED, PAYMENT_SUCCEEDED, PAYMENT_FAILED);

    static {
        // PAYMENT_FAILED cố ý chưa đăng ký: xem shouldKeepEventUntilItsSchemaIsRegistered
        register(PREMIUM_DUE, contract("PremiumDue"));
        registerThenEvolve(PREMIUM_DUE_DLT, contract("PremiumDue"));
        registerThenEvolve(PAYMENT_SUCCEEDED, contract("PaymentSucceeded"));
    }

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::bootstrapServers);
        registry.add("spring.kafka.properties.schema.registry.url", KAFKA::registryUrl);
        registry.add("insurbank.kafka.listeners.auto-startup", () -> "true");
        registry.add("insurbank.outbox.relay.enabled", () -> "true");
    }

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private OutboxPort outbox;

    @Autowired
    private TransactionTemplate tx;

    @Autowired
    private KafkaProperties kafkaProperties;

    @Autowired
    private KafkaTemplate<String, Object> kafka;

    /** Các IT không có Kafka để lại dòng NEW: bỏ đi để lô chỉ chứa sự kiện của test đang chạy. */
    @BeforeEach
    void emptyOutbox() {
        jdbc.update("DELETE FROM payment.outbox_event WHERE status = 'NEW'");
    }

    @Test
    @DisplayName("Registry đã có bản thêm field ở cuối: service bản cũ vẫn gửi được, bằng schema của nó, đúng số tiền")
    void shouldPublishWithOwnSchemaWhenNewerVersionIsRegistered() throws Exception {
        UUID policyId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        tx.executeWithoutResult(s -> outbox.append(new com.insurbank.payment.domain.event.PaymentSucceeded(
                eventId, now(), UUID.randomUUID(), charge(policyId), PaymentChannel.AUTO_DEBIT, "MCB-IT", now())));

        relay.relayPending();

        assertThat(lastErrorOf(eventId)).as("lỗi gửi").isNull();
        assertThat(statusOf(eventId)).isEqualTo("SENT");
        ConsumerRecord<String, byte[]> sent = KAFKA.awaitRecord(PAYMENT_SUCCEEDED, policyId.toString(), TIMEOUT);
        assertThat(schemaId(sent)).isEqualTo(contractId(PAYMENT_SUCCEEDED, "PaymentSucceeded"));
        assertThat(KAFKA.read(sent)).isInstanceOfSatisfying(PaymentSucceeded.class, e -> {
            assertThat(e.getEventId()).isEqualTo(eventId);
            assertThat(e.getAmount()).isEqualByComparingTo("250000.00");
        });
    }

    @Test
    @DisplayName("Schema chưa đăng ký: sự kiện giữ NEW, đăng ký xong thì tự gửi, không cần khởi động lại pod")
    void shouldKeepEventUntilItsSchemaIsRegistered() {
        UUID policyId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        tx.executeWithoutResult(s -> outbox.append(new com.insurbank.payment.domain.event.PaymentFailed(
                eventId, now(), UUID.randomUUID(), charge(policyId), PaymentChannel.AUTO_DEBIT, "INSUFFICIENT_FUNDS",
                null, true, now())));

        relay.relayPending();
        assertThat(statusOf(eventId)).isEqualTo("NEW");
        assertThat(lastErrorOf(eventId)).as("câu lỗi mà docs/runbook-alerts.md dựa vào").contains("Error retrieving Avro schema");

        register(PAYMENT_FAILED, contract("PaymentFailed"));
        relay.relayPending();

        assertThat(statusOf(eventId)).isEqualTo("SENT");
        assertThat(KAFKA.read(KAFKA.awaitRecord(PAYMENT_FAILED, policyId.toString(), TIMEOUT)))
                .isInstanceOfSatisfying(PaymentFailed.class, e -> assertThat(e.getAmount()).isEqualByComparingTo("250000.00"));
    }

    @Test
    @DisplayName("Subject DLT đã có bản mới hơn: message sai dữ liệu vẫn vào được DLT, không làm kẹt partition")
    void shouldDeadLetterWithOwnSchemaWhenNewerVersionIsRegistered() throws Exception {
        PremiumDue invalid = PremiumDue.newBuilder()
                .setEventId(UUID.randomUUID())
                .setOccurredAt(now())
                .setPolicyId(UUID.randomUUID())
                .setPolicyNumber("POL-IT-0001")
                .setPremiumScheduleId(UUID.randomUUID())
                .setInstallmentNo(0) // không hợp lệ
                .setDueDate(LocalDate.of(2026, 12, 25))
                .setAmount(new BigDecimal("250000.00"))
                .setCurrency("VND")
                .setCustomerRef("CUS-IT")
                .setDebitAccountRef("ACCTKN-IT-NONE")
                .setCollectAttempt(1)
                .build();

        kafka.send(PREMIUM_DUE, invalid.getPolicyId().toString(), invalid).get();

        ConsumerRecord<String, byte[]> dead =
                KAFKA.awaitRecord(PREMIUM_DUE_DLT, invalid.getPolicyId().toString(), TIMEOUT);
        assertThat(schemaId(dead)).isEqualTo(contractId(PREMIUM_DUE_DLT, "PremiumDue"));
        assertThat(KAFKA.read(dead)).isEqualTo(invalid);
    }

    /**
     * Profile {@code local} bật {@code auto.register.schemas}. Máy đã chạy demo có sẵn bản mang {@code avro.java.string};
     * bản tự đăng ký tiếp theo phải là đúng hợp đồng.
     */
    @Test
    @DisplayName("Tự đăng ký (profile local): lên Registry đúng nội dung file .avsc, kể cả khi đã có bản cũ từ class Java")
    void shouldAutoRegisterTheContractItself() throws Exception {
        String topic = "local.payment.succeeded";
        register(topic, new AvroSchema(PaymentSucceeded.getClassSchema()));
        Map<String, Object> config = kafkaProperties.buildProducerProperties(null);
        config.put("auto.register.schemas", true); // như application-local.yml
        KafkaAvroSerializer serializer = new KafkaAvroSerializer();
        serializer.configure(config, false);

        serializer.serialize(topic, PaymentSucceeded.newBuilder()
                .setEventId(UUID.randomUUID())
                .setOccurredAt(now())
                .setPaymentId(UUID.randomUUID())
                .setPolicyId(UUID.randomUUID())
                .setPremiumScheduleId(UUID.randomUUID())
                .setInstallmentNo(1)
                .setCustomerRef("CUS-IT")
                .setAmount(new BigDecimal("250000.00"))
                .setCurrency("VND")
                .setChannel("AUTO_DEBIT")
                .setBankReference("MCB-IT")
                .setCompletedAt(now())
                .build());

        assertThat(KAFKA.registry().getLatestSchemaMetadata(subject(topic)).getSchema())
                .isEqualTo(contract("PaymentSucceeded").canonicalString());
    }

    private static void registerThenEvolve(String topic, AvroSchema contract) {
        register(topic, contract);
        register(topic, withOptionalFieldAtEnd(contract));
    }

    private static void register(String topic, AvroSchema schema) {
        try {
            KAFKA.registry().register(subject(topic), schema);
        } catch (Exception e) {
            throw new IllegalStateException("Không đăng ký được schema cho " + topic, e);
        }
    }

    private static int contractId(String topic, String contract) throws Exception {
        return KAFKA.registry().getId(subject(topic), contract(contract));
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }

    private static InstallmentCharge charge(UUID policyId) {
        return new InstallmentCharge(
                policyId, UUID.randomUUID(), 1, "CUS-IT", "ACCTKN-IT-SCHEMA", Money.of("250000", "VND"));
    }

    private String statusOf(UUID outboxId) {
        return jdbc.queryForObject("SELECT status FROM payment.outbox_event WHERE id = ?", String.class, outboxId);
    }

    private String lastErrorOf(UUID outboxId) {
        return jdbc.queryForObject("SELECT last_error FROM payment.outbox_event WHERE id = ?", String.class, outboxId);
    }
}
