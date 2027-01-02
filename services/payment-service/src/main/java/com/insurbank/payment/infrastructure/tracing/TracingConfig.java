package com.insurbank.payment.infrastructure.tracing;

import io.opentelemetry.sdk.trace.SpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.autoconfigure.tracing.SpanExporters;
import org.springframework.boot.actuate.autoconfigure.tracing.otlp.OtlpHttpSpanExporterBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.observation.SecurityObservationSettings;

/** Thay những phần mặc định của Spring Boot không hợp với hệ thống chuyển tiền (ADR-0025). */
@Configuration(proxyBeanMethods = false)
class TracingConfig {

    @Bean
    Sampler traceSampler() {
        return EventRootSampler.parentBased();
    }

    /** Mọi bộ gửi đều đi qua bộ lọc, kể cả bộ gửi thêm sau này. */
    @Bean
    SpanExporters spanExporters(ObjectProvider<SpanExporter> exporters) {
        return SpanExporters.of(exporters.orderedStream().<SpanExporter>map(AllowlistedSpanExporter::new).toList());
    }

    @Bean
    SpanProcessor correlationSpanProcessor() {
        return new CorrelationSpanProcessor();
    }

    /** {@code static}: phải có trước khi Spring Boot tạo các handler. */
    @Bean
    static TracingHandlerGuard tracingHandlerGuard() {
        return new TracingHandlerGuard();
    }

    /** Mất vài span không sao; chờ gửi lại nhiều lần lúc đang tắt pod thì có. */
    @Bean
    OtlpHttpSpanExporterBuilderCustomizer sendOnce() {
        return builder -> builder.setRetryPolicy(null);
    }

    /** Mặc định mỗi request kèm nhiều span về chuỗi bộ lọc bảo mật, che mất phần nghiệp vụ. */
    @Bean
    SecurityObservationSettings securityObservationSettings() {
        return SecurityObservationSettings.noObservations();
    }
}
