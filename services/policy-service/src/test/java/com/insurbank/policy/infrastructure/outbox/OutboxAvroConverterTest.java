package com.insurbank.policy.infrastructure.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.events.v1.ClaimApproved;
import com.insurbank.events.v1.PremiumDue;
import com.insurbank.policy.domain.model.ClaimFixtures;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.PolicyFixtures;
import com.insurbank.policy.domain.model.PolicyStatus;
import io.confluent.kafka.schemaregistry.client.MockSchemaRegistryClient;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.avro.generic.GenericRecord;
import org.junit.jupiter.api.Test;

/** Payload JSON do {@link JdbcOutboxAdapter} ghi phải thành bản ghi Avro đúng hợp đồng {@code contracts/events}. */
class OutboxAvroConverterTest {

    private final ObjectMapper json = new ObjectMapper();
    private final OutboxAvroConverter converter = new OutboxAvroConverter(json);

    private static com.insurbank.policy.domain.event.PremiumDue domainEvent() {
        return new com.insurbank.policy.domain.event.PremiumDue(
                UUID.randomUUID(),
                Instant.parse("2026-11-15T01:00:00.123Z"),
                UUID.randomUUID(),
                "SK-2026-000187",
                UUID.randomUUID(),
                9,
                LocalDate.of(2026, 11, 15),
                Money.of("500000", "VND"),
                "CUS-00187",
                "ACCTKN-00187-01",
                2);
    }

    @Test
    void shouldRoundTripOutboxPayloadToSpecificRecord() throws Exception {
        var event = domainEvent();
        GenericRecord record =
                converter.toAvro("PremiumDue", json.writeValueAsString(JdbcOutboxAdapter.payloadOf(event)));

        // Serialize như relay rồi đọc lại như Payment: chứng minh byte gửi đi khớp class sinh từ hợp đồng
        MockSchemaRegistryClient registry = new MockSchemaRegistryClient();
        Map<String, Object> config = Map.of("schema.registry.url", "mock://ignored", "specific.avro.reader", true);
        try (KafkaAvroSerializer serializer = new KafkaAvroSerializer(registry, config);
                KafkaAvroDeserializer deserializer = new KafkaAvroDeserializer(registry, config)) {
            byte[] bytes = serializer.serialize("insurbank.policy.premium-due.v1", record);
            PremiumDue read = (PremiumDue) deserializer.deserialize("insurbank.policy.premium-due.v1", bytes);

            assertThat(read.getEventId()).isEqualTo(event.eventId());
            assertThat(read.getOccurredAt()).isEqualTo(event.occurredAt());
            assertThat(read.getDueDate()).isEqualTo(LocalDate.of(2026, 11, 15));
            assertThat(read.getAmount()).isEqualByComparingTo("500000.00");
            assertThat(read.getCollectAttempt()).isEqualTo(2);
            assertThat(read.getDebitAccountRef()).isEqualTo("ACCTKN-00187-01");
        }
    }

    @Test
    void shouldRoundTripClaimApprovedWithClauseArrayAndOptionalAssessment() throws Exception {
        var event = com.insurbank.policy.domain.event.ClaimApproved.of(
                UUID.randomUUID(), ClaimFixtures.partialE2(), PolicyFixtures.policy(PolicyStatus.ACTIVE));
        GenericRecord record =
                converter.toAvro("ClaimApproved", json.writeValueAsString(JdbcOutboxAdapter.payloadOf(event)));

        MockSchemaRegistryClient registry = new MockSchemaRegistryClient();
        Map<String, Object> config = Map.of("schema.registry.url", "mock://ignored", "specific.avro.reader", true);
        try (KafkaAvroSerializer serializer = new KafkaAvroSerializer(registry, config);
                KafkaAvroDeserializer deserializer = new KafkaAvroDeserializer(registry, config)) {
            byte[] bytes = serializer.serialize("insurbank.claim.approved.v1", record);
            ClaimApproved read = (ClaimApproved) deserializer.deserialize("insurbank.claim.approved.v1", bytes);

            assertThat(read.getEventId()).isEqualTo(event.eventId());
            assertThat(read.getClaimId()).isEqualTo("CLM-2026-1302");
            assertThat(read.getClaimedAmount()).isEqualByComparingTo("15000000.00");
            assertThat(read.getApprovedAmount()).isEqualByComparingTo("8000000.00");
            assertThat(read.getDecision()).isEqualTo("PARTIAL");
            assertThat(read.getCitedClauses()).isEqualTo(List.of("SK-4.1"));
            assertThat(read.getAssessmentId()).isNull();
            assertThat(read.getPayoutAccountRef()).isEqualTo("ACCTKN-00187-01");
            assertThat(read.getApprovedBy()).isEqualTo("system:auto");
            assertThat(read.getApprovedAt()).isEqualTo(PolicyFixtures.NOW);
        }
    }

    @Test
    void shouldRejectArrayFieldThatIsNotAnArray() throws Exception {
        var event = com.insurbank.policy.domain.event.ClaimApproved.of(
                UUID.randomUUID(), ClaimFixtures.partialE2(), PolicyFixtures.policy(PolicyStatus.ACTIVE));
        Map<String, Object> payload = new java.util.LinkedHashMap<>(JdbcOutboxAdapter.payloadOf(event));
        payload.put("citedClauses", "SK-4.1");

        assertThatThrownBy(() -> converter.toAvro("ClaimApproved", json.writeValueAsString(payload)))
                .isInstanceOf(OutboxPayloadException.class);
    }

    @Test
    void shouldRejectUnknownEventTypeAndMissingField() {
        assertThatThrownBy(() -> converter.toAvro("ClaimPaid", "{}")).isInstanceOf(OutboxPayloadException.class);
        assertThatThrownBy(() -> converter.toAvro("ClaimApproved", "{}")).isInstanceOf(OutboxPayloadException.class);
        assertThatThrownBy(() -> converter.toAvro("PremiumDue", "{\"eventId\":\"" + UUID.randomUUID() + "\"}"))
                .isInstanceOf(OutboxPayloadException.class);
    }
}
