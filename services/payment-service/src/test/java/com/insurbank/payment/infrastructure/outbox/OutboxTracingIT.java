package com.insurbank.payment.infrastructure.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.domain.event.PaymentSucceeded;
import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.infrastructure.tracing.Traces;
import com.insurbank.payment.infrastructure.tracing.TracingHarness;
import com.insurbank.payment.support.AbstractTracingIT;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.NetworkException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.PlatformTransactionManager;

/** Mã vết đi cùng sự kiện qua bảng outbox rồi lên Kafka (ADR-0025). */
class OutboxTracingIT extends AbstractTracingIT {

    private static final String TOPIC = PAYMENT_SUCCEEDED;
    private static final String EVENT_TYPE = "PaymentSucceeded";
    private static final String SPAN_IN_OUTBOX = "outbox " + EVENT_TYPE;

    @Autowired
    private OutboxPort outbox;

    @Autowired
    private Traces traces;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private PlatformTransactionManager transactions;

    @Autowired
    private ProducerFactory<String, Object> producers;

    private final UUID eventId = UUID.randomUUID();
    private final UUID installmentId = UUID.randomUUID();

    @Test
    @DisplayName("Sự kiện ngoài mọi vết: mở một vết mới, mã vết nằm cùng dòng outbox")
    void shouldStoreTraceparentWithTheEvent() {
        try (MDC.MDCCloseable ignored = MDC.putCloseable("correlation_id", "corr-" + eventId)) {
            append(Instant.now());
        }

        assertThat(spansTagged("installment_id", installmentId.toString())).singleElement().satisfies(root -> {
            assertThat(root.getName()).isEqualTo(EVENT_TYPE);
            assertThat(root.getParentSpanContext().isValid()).isFalse();
            assertThat(tag(root, "event.type")).isEqualTo(EVENT_TYPE);
            assertThat(tag(root, "correlation_id")).isEqualTo("corr-" + eventId);
            assertThat(storedTraceparent()).contains(root.getTraceId(), root.getSpanId());
        });
    }

    @Test
    @DisplayName("Thời gian nằm trong outbox là một thanh riêng, và bên nhận nối vào thanh đó")
    void shouldSendTraceparentOfTheWaitInOutbox() {
        append(Instant.now().minusSeconds(5));
        relayUntilSent(relay);

        SpanData waited = onlySpanInOutbox();
        assertThat(Duration.ofNanos(waited.getEndEpochNanos() - waited.getStartEpochNanos()))
                .isBetween(Duration.ofSeconds(5), Duration.ofSeconds(60));
        assertThat(waited.getTraceId()).isEqualTo(traceIdOf(storedTraceparent()));
        assertThat(waited.getParentSpanId()).isEqualTo(spanIdOf(storedTraceparent()));
        assertThat(tag(waited, "attempts")).isEqualTo("1");
        assertThat(tag(waited, "event.type")).isEqualTo(EVENT_TYPE);

        String sent = sentHeader("traceparent");
        assertThat(traceIdOf(sent)).isEqualTo(waited.getTraceId());
        assertThat(spanIdOf(sent)).isEqualTo(waited.getSpanId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"traceparent\": \"rac\"}", "{\"traceparent\": 5}"})
    @DisplayName("Dòng ghi bởi bản code trước, hoặc mã hỏng: vẫn gửi, chỉ là không có vết")
    void shouldSendEventWithMissingOrBrokenTraceparent(String headers) {
        append(Instant.now());
        jdbc.update("UPDATE " + TABLE + " SET headers = ?::jsonb WHERE id = ?", headers, eventId);

        relayUntilSent(relay);

        assertThat(sentHeader("traceparent")).isNull();
        assertThat(spansInOutbox()).isEmpty();
    }

    @Test
    @DisplayName("Gửi lỗi rồi gửi lại được: đúng một thanh, ghi lần thử thứ 2")
    void shouldNotReportFailedSendAsSent() {
        append(Instant.now());
        AtomicBoolean failed = new AtomicBoolean();
        OutboxRelay flaky = relay(traces, new KafkaTemplate<>(producers) {
            @Override
            public CompletableFuture<SendResult<String, Object>> send(ProducerRecord<String, Object> record) {
                String id = new String(record.headers().lastHeader("event_id").value(), StandardCharsets.UTF_8);
                return id.equals(eventId.toString()) && failed.compareAndSet(false, true)
                        ? CompletableFuture.failedFuture(new NetworkException("mất kết nối"))
                        : super.send(record);
            }
        });

        await().atMost(Duration.ofSeconds(30)).until(() -> {
            flaky.relayPending();
            return failed.get();
        });
        assertThat(spansInOutbox()).as("chưa gửi được thì chưa có thanh nào").isEmpty();

        relayUntilSent(flaky);
        assertThat(tag(onlySpanInOutbox(), "attempts")).isEqualTo("2");
    }

    @Test
    @DisplayName("Giao dịch quay lui: không có dòng outbox, không có thanh báo đã gửi")
    void shouldNotShowSentEventWhenTransactionRollsBack() {
        tx.executeWithoutResult(status -> {
            outbox.append(event(Instant.now()));
            status.setRollbackOnly();
        });
        relay.relayPending();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM " + TABLE + " WHERE id = ?", Integer.class, eventId)).isZero();
        assertThat(spansInOutbox()).isEmpty();
    }

    @Test
    @DisplayName("Thư viện lần vết hỏng: sự kiện vẫn được gửi")
    void shouldKeepSendingWhenTracingIsBroken() {
        append(Instant.now());
        relayUntilSent(relay(TracingHarness.broken(), new KafkaTemplate<>(producers)));
        assertThat(sentHeader("correlation_id")).as("header nghiệp vụ không bị ảnh hưởng").isEqualTo(storedHeader("correlation_id"));
    }

    // ------------------------------------------------------------------

    private void append(Instant occurredAt) {
        tx.executeWithoutResult(s -> outbox.append(event(occurredAt)));
    }

    private OutboxRelay relay(Traces with, KafkaTemplate<String, Object> kafka) {
        return new OutboxRelay(
                jdbc, kafka, json, transactions, Clock.systemUTC(), new SimpleMeterRegistry(), with, 10, 10_000);
    }

    private void relayUntilSent(OutboxRelay with) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            with.relayPending();
            assertThat(jdbc.queryForObject("SELECT status FROM " + TABLE + " WHERE id = ?", String.class, eventId))
                    .isEqualTo("SENT");
        });
    }

    private List<SpanData> spansInOutbox() {
        return spansTagged("installment_id", installmentId.toString()).stream()
                .filter(span -> span.getName().equals(SPAN_IN_OUTBOX))
                .toList();
    }

    private SpanData onlySpanInOutbox() {
        List<SpanData> found = spansInOutbox();
        assertThat(found).hasSize(1);
        return found.getFirst();
    }

    private String storedTraceparent() {
        return storedHeader("traceparent");
    }

    private String storedHeader(String name) {
        return jdbc.queryForObject("SELECT headers ->> ? FROM " + TABLE + " WHERE id = ?", String.class, name, eventId);
    }

    private String sentHeader(String name) {
        return header(awaitRecord(TOPIC, avroDeserializer(), r -> eventId.toString().equals(header(r, "event_id"))), name);
    }

    private static final String TABLE = "payment.outbox_event";

    private PaymentSucceeded event(Instant occurredAt) {
        Instant at = occurredAt.truncatedTo(ChronoUnit.MILLIS);
        InstallmentCharge charge = new InstallmentCharge(
                UUID.randomUUID(), installmentId, 1, "CUS-IT", "ACCTKN-IT-TRACE", Money.of("250000", "VND"));
        return new PaymentSucceeded(eventId, at, UUID.randomUUID(), charge, PaymentChannel.AUTO_DEBIT, "MCB-IT", at);
    }
}
