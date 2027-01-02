package com.insurbank.policy.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.insurbank.events.v1.PaymentSucceeded;
import com.insurbank.policy.support.AbstractTracingIT;
import com.insurbank.policy.support.FailingSpans;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Consumer nối tiếp vết của Payment (ADR-0025). */
@ExtendWith(OutputCaptureExtension.class)
class ConsumerTracingIT extends AbstractTracingIT {

    private final String traceparent = newTraceparent();
    private final UUID eventId = UUID.randomUUID();

    @Test
    @DisplayName("PaymentSucceeded kèm mã vết: ghi kết quả thu nằm cùng vết, log có cả mã vết lẫn mã nghiệp vụ")
    void shouldContinueTraceFromKafkaHeader(CapturedOutput output) {
        UUID policy = insertPolicy("ACTIVE", 30);
        UUID schedule = insertSchedule(policy, 1, LocalDate.now(), "COLLECTING", 1, null);

        publish(policy, schedule);

        SpanData consumed = awaitConsumerSpans(1).getFirst();
        assertThat(scheduleStatus(schedule)).isEqualTo("PAID");
        assertThat(consumed.getParentSpanId()).isEqualTo(spanIdOf(traceparent));
        assertThat(tag(consumed, "messaging.source.name")).isEqualTo(TRACED_PAYMENT_SUCCEEDED);
        assertThat(tag(consumed, "correlation_id")).isEqualTo("corr-" + eventId);
        assertThat(output.getOut().lines().filter(line -> line.contains("PaymentSucceeded " + eventId)))
                .singleElement()
                .satisfies(line -> assertThat(line).contains(
                        "[trace=" + traceIdOf(traceparent) + " span=", " corr=corr-" + eventId + "]"));
    }

    @Test
    @DisplayName("Kafka giao lặp: mỗi lần giao một thanh, cùng một vết")
    void shouldKeepOneTraceAcrossRedelivery() {
        UUID policy = insertPolicy("ACTIVE", 30);
        UUID schedule = insertSchedule(policy, 1, LocalDate.now(), "COLLECTING", 1, null);

        publish(policy, schedule);
        publish(policy, schedule);

        assertThat(awaitConsumerSpans(2)).extracting(SpanData::getParentSpanId).containsOnly(spanIdOf(traceparent));
    }

    @Test
    @DisplayName("Sự kiện không khớp kỳ phí: thanh lỗi chỉ ghi loại lỗi, không ghi thông điệp")
    void shouldShowErrorTypeWithoutItsMessage() {
        UUID policy = insertPolicy("ACTIVE", 30);
        UUID unknownSchedule = UUID.randomUUID();

        publish(policy, unknownSchedule);

        assertThat(awaitConsumerSpans(1)).singleElement().satisfies(failed -> {
            assertThat(failed.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            assertThat(tag(failed, "exception")).isEqualTo("InconsistentPaymentResultException");
            assertThat(failed.toString()).doesNotContain(unknownSchedule.toString());
        });
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("brokenLibrary")
    @DisplayName("Thư viện lần vết hỏng ngay trong consumer: kết quả thu vẫn được ghi, sự kiện sau không bị chặn")
    void shouldRecordPaymentWhenTracingLibraryBreaks(FailingSpans.At at, Throwable failure) {
        UUID policy = insertPolicy("ACTIVE", 30);
        UUID schedule = insertSchedule(policy, 1, LocalDate.now().minusMonths(1), "COLLECTING", 1, null);
        UUID next = insertSchedule(policy, 2, LocalDate.now(), "COLLECTING", 1, null);
        failing.breakConsumer(traceIdOf(traceparent), at, failure);

        publish(policy, schedule);
        // Cùng key nên cùng partition, nằm ngay sau
        UUID nextEvent = UUID.randomUUID();
        publishAvro(TRACED_PAYMENT_SUCCEEDED, policy.toString(), succeeded(nextEvent, policy, next, 2),
                Map.of("event_id", nextEvent.toString()));

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(scheduleStatus(next)).isEqualTo("PAID"));
        assertThat(scheduleStatus(schedule)).isEqualTo("PAID");
        assertThat(failing.deliveries(traceIdOf(traceparent))).as("số lần Kafka giao").isEqualTo(1);
    }

    static Stream<Arguments> brokenLibrary() {
        return Stream.of(
                Arguments.of(FailingSpans.At.END, new NoSuchMethodError("hai thư viện lệch phiên bản")),
                Arguments.of(FailingSpans.At.START, new NoSuchMethodError("hai thư viện lệch phiên bản")),
                Arguments.of(FailingSpans.At.START, new IllegalStateException("thư viện lần vết hỏng")));
    }

    private List<SpanData> awaitConsumerSpans(int atLeast) {
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(consumerSpansOf(traceparent)).hasSizeGreaterThanOrEqualTo(atLeast));
        return consumerSpansOf(traceparent);
    }

    private void publish(UUID policy, UUID schedule) {
        publishAvro(TRACED_PAYMENT_SUCCEEDED, policy.toString(), succeeded(eventId, policy, schedule, 1), Map.of(
                "event_id", eventId.toString(), "correlation_id", "corr-" + eventId, "traceparent", traceparent));
    }

    private static PaymentSucceeded succeeded(UUID eventId, UUID policy, UUID schedule, int installmentNo) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        return PaymentSucceeded.newBuilder()
                .setEventId(eventId)
                .setOccurredAt(now)
                .setPaymentId(UUID.randomUUID())
                .setPolicyId(policy)
                .setPremiumScheduleId(schedule)
                .setInstallmentNo(installmentNo)
                .setCustomerRef("CUS-IT")
                .setAmount(new BigDecimal(PREMIUM))
                .setCurrency("VND")
                .setChannel("AUTO_DEBIT")
                .setBankReference("BANK-IT-" + eventId)
                .setCompletedAt(now)
                .build();
    }
}
