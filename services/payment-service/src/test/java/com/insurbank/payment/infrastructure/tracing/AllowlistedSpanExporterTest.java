package com.insurbank.payment.infrastructure.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class AllowlistedSpanExporterTest {

    private final List<SpanData> sent = new ArrayList<>();
    private final SdkTracerProvider provider = SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(new AllowlistedSpanExporter(new Receiver())))
            .build();
    private final Tracer tracer = provider.get("test");

    @AfterEach
    void close() {
        provider.close();
    }

    @Test
    @DisplayName("URL đầy đủ có mã tài khoản: chỉ giữ URI dạng mẫu")
    void shouldDropFullUrlAndAccountRef() {
        tracer.spanBuilder("http get")
                .setAttribute("http.url", "http://payment/v1/accounts/ACCTKN-1/behavior-features")
                .setAttribute("uri", "/v1/accounts/{accountRef}/behavior-features")
                .setAttribute("the.moi.quen.khai", "ACCTKN-1")
                .startSpan()
                .end();

        assertThat(sent).singleElement().satisfies(span -> {
            assertThat(span.getAttributes().asMap()).containsOnlyKeys(AttributeKey.stringKey("uri"));
            assertThat(span.getTotalAttributeCount()).isEqualTo(1);
            assertThat(span.toString()).doesNotContain("ACCTKN-1");
        });
    }

    @Test
    @DisplayName("Lỗi: còn tên loại exception, không còn thông điệp hay stack trace")
    void shouldReduceErrorToExceptionName() {
        Span span = tracer.spanBuilder("bank.debit").startSpan();
        span.recordException(new IllegalStateException("STK 0123456789 không đủ tiền"));
        span.setStatus(StatusCode.ERROR, "STK 0123456789 không đủ tiền");
        span.end();

        assertThat(sent).singleElement().satisfies(data -> {
            assertThat(data.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
            assertThat(data.getStatus().getDescription()).isEmpty();
            assertThat(data.getEvents()).isEmpty();
            assertThat(data.getTotalRecordedEvents()).isZero();
            assertThat(data.getAttributes().get(AttributeKey.stringKey("exception"))).isEqualTo("IllegalStateException");
        });
    }

    private final class Receiver implements SpanExporter {
        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            sent.addAll(spans);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }
    }
}
