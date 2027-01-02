package com.insurbank.payment.adapter.in.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.insurbank.events.v1.PremiumDue;
import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.support.AbstractTracingIT;
import com.insurbank.payment.support.FailingSpans;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/** Consumer nối tiếp vết của bên gửi, và sự kiện kết quả vẫn nằm trong vết đó (ADR-0025). */
@ExtendWith(OutputCaptureExtension.class)
class ConsumerTracingIT extends AbstractTracingIT {

    private final String traceparent = newTraceparent();

    @Autowired
    private DistributedLockPort locks;

    @Test
    @DisplayName("PremiumDue kèm mã vết: consumer và PaymentSucceeded nằm cùng một vết, tìm được bằng mã nghiệp vụ")
    void shouldContinueTraceFromKafkaHeader() {
        PremiumDue event = premiumDue(openAccount("1000000", "ACTIVE"));

        publish(event);

        SpanData consumed = awaitConsumerSpans(1).getFirst();
        assertThat(consumed.getParentSpanId()).isEqualTo(spanIdOf(traceparent));
        assertThat(tag(consumed, "messaging.source.name")).isEqualTo(TRACED_PREMIUM_DUE);
        assertThat(tag(consumed, "correlation_id")).isEqualTo("corr-" + event.getEventId());

        String stored = jdbc.queryForObject(
                "SELECT headers ->> 'traceparent' FROM payment.outbox_event WHERE payload ->> 'premiumScheduleId' = ?",
                String.class, event.getPremiumScheduleId().toString());
        assertThat(traceIdOf(stored)).isEqualTo(traceIdOf(traceparent));
        assertThat(spanIdOf(stored)).isEqualTo(consumed.getSpanId());
    }

    @Test
    @DisplayName("Kafka giao lại sau lỗi tạm thời: cùng một vết, thanh lỗi chỉ ghi loại lỗi")
    void shouldKeepOneTraceAcrossRedelivery() throws Exception {
        String account = openAccount("1000000", "ACTIVE");
        PremiumDue event = premiumDue(account);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try (ExecutorService otherPod = Executors.newSingleThreadExecutor()) {
            otherPod.submit(() -> locks.callWithLock("lock:policy:" + event.getPolicyId(), Duration.ofSeconds(2), () -> {
                held.countDown();
                return awaitQuietly(release);
            }));
            try {
                assertThat(held.await(10, TimeUnit.SECONDS)).as("pod khác đang giữ khóa hợp đồng").isTrue();
                publish(event);
                awaitConsumerSpans(1);
            } finally {
                release.countDown();
            }
        }

        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(balanceOf(account)).isEqualByComparingTo("750000"));
        List<SpanData> deliveries = awaitConsumerSpans(2);
        assertThat(deliveries.getFirst()).satisfies(failed -> {
            assertThat(failed.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            assertThat(tag(failed, "exception")).isEqualTo("LockNotAcquiredException");
            assertThat(failed.toString()).doesNotContain(event.getPolicyId().toString());
        });
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(consumerSpansOf(traceparent).getLast()
                        .getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR));
    }

    @Test
    @DisplayName("Dòng log của một giao dịch có cả mã vết lẫn mã nghiệp vụ")
    void shouldPrintTraceAndBusinessIdsInLog(CapturedOutput output) {
        PremiumDue event = premiumDue(openAccount("1000000", "ACTIVE"));

        publish(event);
        awaitConsumerSpans(1);

        assertThat(output.getOut().lines().filter(line -> line.contains("PremiumDue " + event.getEventId())))
                .singleElement()
                .satisfies(line -> assertThat(line).contains(
                        "[trace=" + traceIdOf(traceparent) + " span=", " corr=corr-" + event.getEventId() + "]"));
    }

    @ParameterizedTest(name = "{0}: {1}")
    @MethodSource("brokenLibrary")
    @DisplayName("Thư viện lần vết hỏng ngay trong consumer: phí vẫn được thu đúng một lần, sự kiện sau không bị chặn")
    void shouldCollectOnceWhenTracingLibraryBreaks(FailingSpans.At at, Throwable failure) {
        String account = openAccount("1000000", "ACTIVE");
        String nextAccount = openAccount("1000000", "ACTIVE");
        PremiumDue event = premiumDue(account);
        PremiumDue next = premiumDue(nextAccount);
        failing.breakConsumer(traceIdOf(traceparent), at, failure);

        publish(event);
        // Cùng key nên cùng partition, nằm ngay sau
        publishAvro(TRACED_PREMIUM_DUE, event.getPolicyId().toString(), next, Map.of("event_id", next.getEventId().toString()));

        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(balanceOf(nextAccount)).isEqualByComparingTo("750000"));
        assertThat(balanceOf(account)).isEqualByComparingTo("750000");
        assertThat(failing.deliveries(traceIdOf(traceparent))).as("số lần Kafka giao").isEqualTo(1);
    }

    static Stream<Arguments> brokenLibrary() {
        return Stream.of(
                Arguments.of(FailingSpans.At.START, new IllegalStateException("thư viện lần vết hỏng")),
                Arguments.of(FailingSpans.At.START, new NoSuchMethodError("hai thư viện lệch phiên bản")),
                Arguments.of(FailingSpans.At.END, new NoSuchMethodError("hai thư viện lệch phiên bản")));
    }

    private static boolean awaitQuietly(CountDownLatch latch) {
        try {
            return latch.await(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private List<SpanData> awaitConsumerSpans(int atLeast) {
        await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(consumerSpansOf(traceparent)).hasSizeGreaterThanOrEqualTo(atLeast));
        return consumerSpansOf(traceparent);
    }

    private void publish(PremiumDue event) {
        publishAvro(TRACED_PREMIUM_DUE, event.getPolicyId().toString(), event, Map.of(
                "event_id", event.getEventId().toString(),
                "correlation_id", "corr-" + event.getEventId(),
                "traceparent", traceparent));
    }

    private static PremiumDue premiumDue(String accountRef) {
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
                .setCollectAttempt(1)
                .build();
    }
}
