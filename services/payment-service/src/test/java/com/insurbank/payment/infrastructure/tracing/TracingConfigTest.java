package com.insurbank.payment.infrastructure.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.otlp.OtlpTracingAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.config.observation.SecurityObservationSettings;

/** Cấu hình thật của service (application.yml) với bộ gửi vết thật, không khởi động cả ứng dụng. */
class TracingConfigTest {

    private static final String ENDPOINT = "management.otlp.tracing.endpoint=";

    private final ApplicationContextRunner service = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(
                    ObservationAutoConfiguration.class,
                    OpenTelemetryAutoConfiguration.class,
                    MicrometerTracingAutoConfiguration.class,
                    OpenTelemetryTracingAutoConfiguration.class,
                    OtlpTracingAutoConfiguration.class))
            .withUserConfiguration(TracingConfig.class);

    @Test
    @DisplayName("Không khai nơi nhận: không có bộ gửi, không gửi gì")
    void shouldNotCreateExporterWithoutEndpoint() {
        service.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(OtlpHttpSpanExporter.class));
    }

    @Test
    @DisplayName("Có nơi nhận: span được gửi qua OTLP/HTTP và đã qua bộ lọc")
    void shouldPostSpansToConfiguredEndpoint() throws IOException {
        List<String> bodies = new CopyOnWriteArrayList<>();
        HttpServer receiver = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        receiver.createContext("/v1/traces", exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        receiver.start();
        try {
            service.withPropertyValues(ENDPOINT + "http://127.0.0.1:" + receiver.getAddress().getPort() + "/v1/traces")
                    .run(context -> {
                        Tracer tracer = context.getBean(Tracer.class);
                        tracer.spanBuilder().name("PremiumDue").kind(Span.Kind.PRODUCER)
                                .tag("event.type", "PremiumDue").tag("bi-mat", "ACCTKN-1").start().end();
                        flush(context.getBean(SdkTracerProvider.class));
                    });
        } finally {
            receiver.stop(0);
        }

        assertThat(bodies).singleElement().satisfies(body -> assertThat(body)
                .contains("PremiumDue", "event.type", "service.name")
                .doesNotContain("ACCTKN-1", "bi-mat"));
    }

    @Test
    @DisplayName("Nơi nhận báo lỗi tạm thời (503): bỏ lô đó, không gửi lại nhiều lần")
    void shouldSendOnceWhenReceiverIsFailing() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        HttpServer receiver = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        receiver.createContext("/v1/traces", exchange -> {
            requests.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        receiver.start();
        try {
            service.withPropertyValues(ENDPOINT + "http://127.0.0.1:" + receiver.getAddress().getPort() + "/v1/traces")
                    .run(context -> {
                        context.getBean(Tracer.class).spanBuilder().name("PremiumDue").kind(Span.Kind.PRODUCER).start().end();
                        context.getBean(SdkTracerProvider.class).forceFlush().join(5, TimeUnit.SECONDS);
                    });
        } finally {
            receiver.stop(0);
        }
        assertThat(requests).hasValue(1);
    }

    @Test
    @DisplayName("Nơi nhận chết: lúc tắt service không phải chờ lâu")
    void shouldCloseQuicklyWhenEndpointIsDead() throws IOException {
        long[] closingStartedAt = new long[1];
        service.withPropertyValues(ENDPOINT + "http://127.0.0.1:" + closedPort() + "/v1/traces").run(context -> {
            Tracer tracer = context.getBean(Tracer.class);
            for (int i = 0; i < 10; i++) {
                tracer.spanBuilder().name("PremiumDue").kind(Span.Kind.PRODUCER).start().end();
            }
            closingStartedAt[0] = System.nanoTime();
            context.close();
        });
        assertThat(Duration.ofNanos(System.nanoTime() - closingStartedAt[0])).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("Spring Security không thêm thanh nào vào vết")
    void shouldSilenceSecurityObservations() {
        service.run(context -> {
            SecurityObservationSettings settings = context.getBean(SecurityObservationSettings.class);
            assertThat(settings.shouldObserveRequests()).isFalse();
            assertThat(settings.shouldObserveAuthentications()).isFalse();
            assertThat(settings.shouldObserveAuthorizations()).isFalse();
        });
    }

    private static void flush(SdkTracerProvider provider) {
        assertThat(provider.forceFlush().join(5, TimeUnit.SECONDS).isSuccess()).isTrue();
    }

    private static int closedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
