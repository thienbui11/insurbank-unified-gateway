package com.insurbank.policy.infrastructure.outbox;

import static com.insurbank.policy.support.EventContracts.contract;
import static com.insurbank.policy.support.EventContracts.withOptionalFieldAtEnd;
import static com.insurbank.policy.support.EventContracts.withSwappedFields;
import static com.insurbank.policy.support.KafkaWithSchemaRegistry.schemaId;
import static com.insurbank.policy.support.KafkaWithSchemaRegistry.subject;
import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.events.v1.ClaimApproved;
import com.insurbank.events.v1.PaymentSucceeded;
import com.insurbank.events.v1.PremiumDue;
import com.insurbank.policy.application.port.out.OutboxPort;
import com.insurbank.policy.domain.model.ClaimDecision;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.support.AbstractPolicyIT;
import com.insurbank.policy.support.KafkaWithSchemaRegistry;
import io.confluent.kafka.schemaregistry.avro.AvroSchema;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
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
class ProducerSchemaIT extends AbstractPolicyIT {

    private static final String PREMIUM_DUE = "insurbank.policy.premium-due.v1";
    private static final String CLAIM_APPROVED = "insurbank.claim.approved.v1";
    private static final String PAYMENT_SUCCEEDED = "insurbank.payment.succeeded.v1";
    private static final String PAYMENT_SUCCEEDED_DLT = PAYMENT_SUCCEEDED + ".DLT";
    private static final String PAYMENT_FAILED = "insurbank.payment.failed.v1";
    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private static final KafkaWithSchemaRegistry KAFKA = KafkaWithSchemaRegistry.start(
            PREMIUM_DUE, CLAIM_APPROVED, PAYMENT_SUCCEEDED, PAYMENT_SUCCEEDED_DLT, PAYMENT_FAILED);

    static {
        register(PREMIUM_DUE, contract("PremiumDue"));
        register(PREMIUM_DUE, withOptionalFieldAtEnd(contract("PremiumDue")));
        register(CLAIM_APPROVED, contract("ClaimApproved"));
        register(CLAIM_APPROVED, withSwappedFields(contract("ClaimApproved"), "claimedAmount", "approvedAmount"));
        register(PAYMENT_SUCCEEDED, contract("PaymentSucceeded"));
        register(PAYMENT_SUCCEEDED_DLT, contract("PaymentSucceeded"));
        register(PAYMENT_SUCCEEDED_DLT, withOptionalFieldAtEnd(contract("PaymentSucceeded")));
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
        jdbc.update("DELETE FROM policy.outbox_event WHERE status = 'NEW'");
    }

    @Test
    @DisplayName("Registry đã có bản thêm field ở cuối: service bản cũ vẫn gửi được, bằng schema của nó, đúng số tiền")
    void shouldPublishWithOwnSchemaWhenNewerVersionIsRegistered() throws Exception {
        UUID policyId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        tx.executeWithoutResult(s -> outbox.append(new com.insurbank.policy.domain.event.PremiumDue(
                eventId, now(), policyId, "SK-IT-0001", UUID.randomUUID(), 1, LocalDate.of(2026, 12, 25),
                Money.of("500000", "VND"), "CUS-IT", "ACCTKN-IT-SCHEMA", 1)));

        relay.relayPending();

        assertThat(lastErrorOf(eventId)).as("lỗi gửi").isNull();
        assertThat(statusOf(eventId)).isEqualTo("SENT");
        ConsumerRecord<String, byte[]> sent = KAFKA.awaitRecord(PREMIUM_DUE, policyId.toString(), TIMEOUT);
        assertThat(schemaId(sent)).isEqualTo(contractId(PREMIUM_DUE, "PremiumDue"));
        assertThat(KAFKA.read(sent)).isInstanceOfSatisfying(PremiumDue.class, e -> {
            assertThat(e.getEventId()).isEqualTo(eventId);
            assertThat(e.getAmount()).isEqualByComparingTo("500000.00");
        });
    }

    /** Schema Registry cho qua thay đổi này, vì luật tương thích của Avro ghép field theo tên. Sai là chi nhầm tiền. */
    @Test
    @DisplayName("Registry đã có bản đổi chỗ claimedAmount và approvedAmount: Payment vẫn đọc đúng số tiền được duyệt")
    void shouldNotSwapMoneyFieldsWhenNewerVersionReordersThem() throws Exception {
        UUID policyId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        tx.executeWithoutResult(s -> outbox.append(new com.insurbank.policy.domain.event.ClaimApproved(
                eventId, now(), "CLM-SCHEMA-0001", policyId, "SK-IT-0001", "CUS-IT", "ACCTKN-IT-SCHEMA",
                Money.of("15000000", "VND"), Money.of("8000000", "VND"), ClaimDecision.PARTIAL, List.of("SK-4.1"), 0,
                null, "system:auto", now())));

        relay.relayPending();

        assertThat(statusOf(eventId)).isEqualTo("SENT");
        assertThat(KAFKA.read(KAFKA.awaitRecord(CLAIM_APPROVED, policyId.toString(), TIMEOUT)))
                .isInstanceOfSatisfying(ClaimApproved.class, e -> {
                    assertThat(e.getApprovedAmount()).as("số tiền chi").isEqualByComparingTo("8000000.00");
                    assertThat(e.getClaimedAmount()).as("số tiền yêu cầu").isEqualByComparingTo("15000000.00");
                });
    }

    @Test
    @DisplayName("Subject DLT đã có bản mới hơn: sự kiện không khớp kỳ phí vẫn vào được DLT, không làm kẹt partition")
    void shouldDeadLetterWithOwnSchemaWhenNewerVersionIsRegistered() throws Exception {
        PaymentSucceeded inconsistent = paymentSucceeded(insertPolicy("ACTIVE", 30));

        kafka.send(PAYMENT_SUCCEEDED, inconsistent.getPolicyId().toString(), inconsistent).get();

        ConsumerRecord<String, byte[]> dead =
                KAFKA.awaitRecord(PAYMENT_SUCCEEDED_DLT, inconsistent.getPolicyId().toString(), TIMEOUT);
        assertThat(schemaId(dead)).isEqualTo(contractId(PAYMENT_SUCCEEDED_DLT, "PaymentSucceeded"));
        assertThat(KAFKA.read(dead)).isEqualTo(inconsistent);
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

        serializer.serialize(topic, paymentSucceeded(UUID.randomUUID()));

        assertThat(KAFKA.registry().getLatestSchemaMetadata(subject(topic)).getSchema())
                .isEqualTo(contract("PaymentSucceeded").canonicalString());
    }

    /** Kỳ phí không tồn tại nên Policy phải đưa vào DLT. */
    private static PaymentSucceeded paymentSucceeded(UUID policyId) {
        return PaymentSucceeded.newBuilder()
                .setEventId(UUID.randomUUID())
                .setOccurredAt(now())
                .setPaymentId(UUID.randomUUID())
                .setPolicyId(policyId)
                .setPremiumScheduleId(UUID.randomUUID())
                .setInstallmentNo(1)
                .setCustomerRef("CUS-IT")
                .setAmount(new BigDecimal("500000.00"))
                .setCurrency("VND")
                .setChannel("AUTO_DEBIT")
                .setBankReference("BANK-IT")
                .setCompletedAt(now())
                .build();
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

    private String statusOf(UUID outboxId) {
        return jdbc.queryForObject("SELECT status FROM policy.outbox_event WHERE id = ?", String.class, outboxId);
    }

    private String lastErrorOf(UUID outboxId) {
        return jdbc.queryForObject("SELECT last_error FROM policy.outbox_event WHERE id = ?", String.class, outboxId);
    }
}
