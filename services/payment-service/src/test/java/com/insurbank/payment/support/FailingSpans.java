package com.insurbank.payment.support;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.propagation.Propagator;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.config.BeanPostProcessor;

/**
 * Làm thư viện lần vết hỏng ngay trong consumer, chỉ với vết được chọn: dùng chung được một Spring context với các IT lần
 * vết khác. Hai điểm hỏng là hai chỗ mà thư viện không tự bắt lỗi: lúc đọc mã vết từ header, và một {@link Error} lúc
 * đóng span (lỗi thường ở đó thì OpenTelemetry tự nuốt).
 */
public final class FailingSpans implements BeanPostProcessor, SpanProcessor {

    public enum At { START, END }

    private record Plan(At at, Throwable failure, AtomicInteger deliveries) {
        void failIf(At moment) {
            if (at != moment) {
                return;
            }
            if (failure instanceof Error error) {
                throw error;
            }
            throw (RuntimeException) failure;
        }
    }

    private final Map<String, Plan> plans = new ConcurrentHashMap<>();

    public void breakConsumer(String traceId, At at, Throwable failure) {
        plans.put(traceId, new Plan(at, failure, new AtomicInteger()));
    }

    /** Số lần Kafka giao message của vết này. */
    public int deliveries(String traceId) {
        return plans.get(traceId).deliveries().get();
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        return bean instanceof Propagator propagator ? new Reading(propagator) : bean;
    }

    private final class Reading implements Propagator {

        private final Propagator real;

        private Reading(Propagator real) {
            this.real = real;
        }

        @Override
        public <C> Span.Builder extract(C carrier, Getter<C> getter) {
            String traceparent = getter.get(carrier, "traceparent");
            Plan plan = traceparent == null ? null : plans.get(traceparent.split("-")[1]);
            if (plan != null) {
                plan.deliveries().incrementAndGet();
                plan.failIf(At.START);
            }
            return real.extract(carrier, getter);
        }

        @Override
        public <C> void inject(TraceContext context, C carrier, Setter<C> setter) {
            real.inject(context, carrier, setter);
        }

        @Override
        public List<String> fields() {
            return real.fields();
        }
    }

    @Override
    public void onEnd(ReadableSpan span) {
        Plan plan = plans.get(span.getSpanContext().getTraceId());
        if (plan != null && span.getKind() == SpanKind.CONSUMER) {
            plan.failIf(At.END);
        }
    }

    @Override
    public boolean isEndRequired() {
        return true;
    }

    @Override
    public void onStart(Context parent, ReadWriteSpan span) {}

    @Override
    public boolean isStartRequired() {
        return false;
    }
}
