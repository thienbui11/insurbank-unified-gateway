package com.insurbank.payment.infrastructure.tracing;

import com.insurbank.payment.support.CollectedSpans;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelPropagator;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.micrometer.tracing.propagation.Propagator;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.propagation.ContextPropagators;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** {@link Traces} với thư viện lần vết thật, không cần Spring. Dùng chung cho các unit test. */
public final class TracingHarness implements AutoCloseable {

    public final CollectedSpans spans = new CollectedSpans();
    public final Tracer tracer;
    public final Traces traces;

    private final SdkTracerProvider provider;
    private final Propagator propagator;

    public TracingHarness() {
        provider = SdkTracerProvider.builder()
                .setSampler(EventRootSampler.parentBased())
                .addSpanProcessor(new CorrelationSpanProcessor())
                .addSpanProcessor(SimpleSpanProcessor.create(new AllowlistedSpanExporter(spans)))
                .build();
        io.opentelemetry.api.trace.Tracer otel = provider.get("test");
        tracer = new OtelTracer(otel, new OtelCurrentTraceContext(), event -> {});
        propagator = new OtelPropagator(ContextPropagators.create(W3CTraceContextPropagator.getInstance()), otel);
        traces = new Traces(tracer, propagator, Clock.systemUTC());
    }

    /** Chạy {@code action} trong một vết đang được ghi, như khi có request từ Gateway. */
    public <T> T inRecordedTrace(Supplier<T> action) {
        return inSpan(tracer.spanBuilder().setNoParent().name("request").kind(Span.Kind.PRODUCER).start(), action);
    }

    /** Chạy {@code action} trong một span không được ghi, như trong job quét. */
    public <T> T inUnrecordedSpan(Supplier<T> action) {
        return inSpan(tracer.spanBuilder().setNoParent().name("job").start(), action);
    }

    private <T> T inSpan(Span span, Supplier<T> action) {
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            return action.get();
        } finally {
            span.end();
        }
    }

    /** Mọi lời gọi vào thư viện lần vết đều ném lỗi. */
    public static Traces broken() {
        return new Traces(failing(Tracer.class), failing(Propagator.class), Clock.systemUTC());
    }

    /** Mở span được, nhưng gắn thẻ, báo lỗi hay đóng span thì ném lỗi. */
    public Traces breakingLate() {
        return new Traces(
                failingOn(Set.of("tag", "error", "end"), Tracer.class, tracer),
                failingOn(Set.of(), Propagator.class, propagator),
                Clock.systemUTC());
    }

    @Override
    public void close() {
        provider.close();
    }

    private static <T> T failing(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            throw new IllegalStateException("thư viện lần vết hỏng");
        }));
    }

    private static final Map<Class<?>, Class<?>> WRAPPED =
            Map.of(Span.class, Span.class, Span.Builder.class, Span.Builder.class);

    private static <T> T failingOn(Set<String> methods, Class<T> type, T real) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
            if (methods.contains(method.getName())) {
                throw new IllegalStateException("thư viện lần vết hỏng ở " + method.getName());
            }
            Object result;
            try {
                result = method.invoke(real, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            Class<?> returned = WRAPPED.get(method.getReturnType());
            Set<String> late = Set.of("tag", "error", "end");
            return returned == null || result == null ? result : wrap(late, returned, result);
        }));
    }

    private static <T> Object wrap(Set<String> methods, Class<T> type, Object real) {
        return failingOn(methods, type, type.cast(real));
    }
}
