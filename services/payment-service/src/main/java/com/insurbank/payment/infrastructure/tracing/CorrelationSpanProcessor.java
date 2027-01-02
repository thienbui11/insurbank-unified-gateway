package com.insurbank.payment.infrastructure.tracing;

import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import org.slf4j.MDC;

/** Span mở lúc log đang mang mã nghiệp vụ thì mang cùng mã đó: gõ mã hồ sơ vào Jaeger là ra mọi vết của nó. */
final class CorrelationSpanProcessor implements SpanProcessor {

    @Override
    public void onStart(Context parent, ReadWriteSpan span) {
        String correlationId = MDC.get(Traces.CORRELATION_ID);
        if (correlationId != null) {
            span.setAttribute(Traces.CORRELATION_ID, correlationId);
        }
    }

    @Override
    public boolean isStartRequired() {
        return true;
    }

    @Override
    public void onEnd(ReadableSpan span) {}

    @Override
    public boolean isEndRequired() {
        return false;
    }
}
