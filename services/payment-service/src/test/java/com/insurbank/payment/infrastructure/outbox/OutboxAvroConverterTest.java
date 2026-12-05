package com.insurbank.payment.infrastructure.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.insurbank.events.v1.PaymentFailed;
import com.insurbank.events.v1.PaymentSucceeded;
import com.insurbank.payment.domain.event.PaymentEvent;
import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.PaymentChannel;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import org.apache.avro.generic.GenericDatumWriter;
import org.apache.avro.generic.GenericRecord;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.specific.SpecificDatumReader;
import org.junit.jupiter.api.Test;

/**
 * Payload JSONB do {@link JdbcOutboxAdapter} ghi phải chuyển được sang Avro đúng hợp đồng: kiểm tra bằng cách
 * serialize rồi đọc lại bằng class sinh từ {@code contracts/events}, như consumer phía Policy và AI sẽ làm.
 */
class OutboxAvroConverterTest {

    private static final UUID EVENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000501");
    private static final UUID PAYMENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000301");
    private static final UUID POLICY_ID = UUID.fromString("0193f000-0000-7000-8000-000000000101");
    private static final UUID SCHEDULE_ID = UUID.fromString("0193f000-0000-7000-8000-000000000201");
    private static final Instant OCCURRED = Instant.parse("2026-11-15T01:00:00.123Z");
    private static final InstallmentCharge CHARGE = new InstallmentCharge(
            POLICY_ID, SCHEDULE_ID, 3, "CUS-00187", "ACCTKN-00187-01", Money.of("1250000", "VND"));

    private final ObjectMapper json = new ObjectMapper();
    private final OutboxAvroConverter converter = new OutboxAvroConverter(json);

    @Test
    void paymentSucceededPayloadMatchesContract() throws IOException {
        var event = new com.insurbank.payment.domain.event.PaymentSucceeded(
                EVENT_ID, OCCURRED, PAYMENT_ID, CHARGE, PaymentChannel.AUTO_DEBIT, "MCB-0001", OCCURRED);

        PaymentSucceeded avro = roundTrip(converter.toAvro("PaymentSucceeded", payload(event)), PaymentSucceeded.class);

        assertThat(avro.getEventId()).isEqualTo(EVENT_ID);
        assertThat(avro.getOccurredAt()).isEqualTo(OCCURRED);
        assertThat(avro.getPaymentId()).isEqualTo(PAYMENT_ID);
        assertThat(avro.getPolicyId()).isEqualTo(POLICY_ID);
        assertThat(avro.getPremiumScheduleId()).isEqualTo(SCHEDULE_ID);
        assertThat(avro.getInstallmentNo()).isEqualTo(3);
        assertThat(avro.getCustomerRef()).isEqualTo("CUS-00187");
        assertThat(avro.getAmount()).isEqualByComparingTo("1250000.00");
        assertThat(avro.getAmount().scale()).isEqualTo(2);
        assertThat(avro.getCurrency()).isEqualTo("VND");
        assertThat(avro.getChannel()).isEqualTo("AUTO_DEBIT");
        assertThat(avro.getBankReference()).isEqualTo("MCB-0001");
        assertThat(avro.getCompletedAt()).isEqualTo(OCCURRED);
    }

    @Test
    void paymentFailedPayloadWithNullMessageMatchesContract() throws IOException {
        var event = new com.insurbank.payment.domain.event.PaymentFailed(
                EVENT_ID, OCCURRED, PAYMENT_ID, CHARGE, PaymentChannel.AUTO_DEBIT, "ACCOUNT_BLOCKED", null, false, OCCURRED);

        PaymentFailed avro = roundTrip(converter.toAvro("PaymentFailed", payload(event)), PaymentFailed.class);

        assertThat(avro.getFailureCode()).isEqualTo("ACCOUNT_BLOCKED");
        assertThat(avro.getFailureMessage()).isNull();
        assertThat(avro.getRetryable()).isFalse();
        assertThat(avro.getAmount()).isEqualByComparingTo("1250000.00");
    }

    @Test
    void rejectsAmountWithMoreThanTwoDecimals() throws IOException {
        ObjectNode node = succeededPayload();
        node.put("amount", "1250000.005");

        assertThatThrownBy(() -> converter.toAvro("PaymentSucceeded", node.toString()))
                .isInstanceOf(OutboxPayloadException.class)
                .hasMessageContaining("amount");
    }

    @Test
    void rejectsAmountStoredAsJsonNumberToAvoidDoublePrecisionLoss() throws IOException {
        ObjectNode node = succeededPayload();
        node.put("amount", 1250000.5);

        assertThatThrownBy(() -> converter.toAvro("PaymentSucceeded", node.toString()))
                .isInstanceOf(OutboxPayloadException.class);
    }

    @Test
    void rejectsMissingRequiredField() throws IOException {
        ObjectNode node = succeededPayload();
        node.remove("bankReference");

        assertThatThrownBy(() -> converter.toAvro("PaymentSucceeded", node.toString()))
                .isInstanceOf(OutboxPayloadException.class)
                .hasMessageContaining("bankReference");
    }

    @Test
    void rejectsMalformedUuid() throws IOException {
        ObjectNode node = succeededPayload();
        node.put("paymentId", "not-a-uuid");

        assertThatThrownBy(() -> converter.toAvro("PaymentSucceeded", node.toString()))
                .isInstanceOf(OutboxPayloadException.class)
                .hasMessageContaining("paymentId");
    }

    @Test
    void rejectsUnknownEventTypeAndInvalidJson() {
        assertThatThrownBy(() -> converter.toAvro("PaymentRefunded", "{}")).isInstanceOf(OutboxPayloadException.class);
        assertThatThrownBy(() -> converter.toAvro("PaymentSucceeded", "{not json"))
                .isInstanceOf(OutboxPayloadException.class);
    }

    private ObjectNode succeededPayload() throws IOException {
        var event = new com.insurbank.payment.domain.event.PaymentSucceeded(
                EVENT_ID, OCCURRED, PAYMENT_ID, CHARGE, PaymentChannel.AUTO_DEBIT, "MCB-0001", OCCURRED);
        return (ObjectNode) json.readTree(payload(event));
    }

    private String payload(PaymentEvent event) throws IOException {
        return json.writeValueAsString(JdbcOutboxAdapter.payloadOf(event));
    }

    private static <T> T roundTrip(GenericRecord record, Class<T> type) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BinaryEncoder encoder = EncoderFactory.get().binaryEncoder(out, null);
        new GenericDatumWriter<GenericRecord>(record.getSchema()).write(record, encoder);
        encoder.flush();
        return new SpecificDatumReader<>(type).read(null, DecoderFactory.get().binaryDecoder(out.toByteArray(), null));
    }
}
