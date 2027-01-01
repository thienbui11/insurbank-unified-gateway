package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.in.AutoDebitResult;
import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.application.port.out.LockNotAcquiredException;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.support.AbstractPaymentIT;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Nơi nhận vết chết không được đổi kết quả thu tiền (ADR-0025). Mọi lần giao ở đây đều được ghi vết và gửi đi thật. */
@AutoConfigureObservability(metrics = false)
@DirtiesContext // chỉ lớp này dùng cấu hình đó: không giữ thêm một pool kết nối trong cache
class AutoDebitWithDeadTraceReceiverIT extends AbstractPaymentIT {

    @Autowired
    private ExecuteAutoDebitUseCase useCase;

    @Autowired
    private Tracer tracer;

    @Autowired
    private ObjectProvider<OtlpHttpSpanExporter> exporter;

    @DynamicPropertySource
    static void deadReceiver(DynamicPropertyRegistry registry) throws IOException {
        try (ServerSocket closed = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            String endpoint = "http://127.0.0.1:" + closed.getLocalPort() + "/v1/traces";
            registry.add("management.otlp.tracing.endpoint", () -> endpoint);
        }
        registry.add("management.tracing.opentelemetry.export.schedule-delay", () -> "100ms");
    }

    @Test
    @DisplayName("50 lần giao cùng lúc, nơi nhận vết chết: vẫn đúng một payment SUCCEEDED, trừ tiền đúng một lần")
    void shouldDebitOnceWhenTraceReceiverIsDown() throws Exception {
        assertThat(exporter.getIfAvailable()).as("bộ gửi vết đang bật").isNotNull();
        String account = openAccount("1000000", "ACTIVE");
        UUID scheduleId = UUID.randomUUID();
        ExecuteAutoDebitCommand command = ExecuteAutoDebitCommand.of(
                UUID.randomUUID(), UUID.randomUUID(), scheduleId, 1, 1, "CUS-IT", account, Money.of("250000", "VND"));

        int threads = 50;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<AutoDebitResult>> futures = new ArrayList<>();
        List<AutoDebitResult> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return executeInTrace(command);
                }));
            }
            start.countDown();
            for (Future<AutoDebitResult> f : futures) {
                results.add(f.get(60, TimeUnit.SECONDS));
            }
        }

        assertThat(results).hasSize(threads).extracting(AutoDebitResult::paymentId).containsOnly(results.getFirst().paymentId());
        assertThat(results).filteredOn(r -> !r.replayed()).hasSize(1);
        assertThat(jdbc.queryForList(
                        "SELECT status FROM payment.payment WHERE premium_schedule_id = ?", String.class, scheduleId))
                .containsExactly("SUCCEEDED");
        assertThat(balanceOf(account)).as("trừ đúng một lần").isEqualByComparingTo("750000");
        assertThat(count("SELECT count(*) FROM payment.outbox_event WHERE payload ->> 'premiumScheduleId' = ?"
                        + " AND headers ->> 'traceparent' IS NOT NULL", scheduleId.toString()))
                .as("sự kiện vẫn mang mã vết").isEqualTo(1);
    }

    /** Như consumer: lock bận thì Kafka giao lại. */
    private AutoDebitResult executeInTrace(ExecuteAutoDebitCommand command) throws InterruptedException {
        for (int delivery = 1; ; delivery++) {
            Span span = tracer.spanBuilder().setNoParent().name("delivery").kind(Span.Kind.PRODUCER).start();
            try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
                return useCase.execute(command);
            } catch (LockNotAcquiredException e) {
                if (delivery >= 20) {
                    throw e;
                }
            } finally {
                span.end();
            }
            Thread.sleep(100L * delivery);
        }
    }
}
