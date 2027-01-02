package com.insurbank.payment.infrastructure.tracing;

import static org.assertj.core.api.Assertions.assertThat;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingDecision;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class EventRootSamplerTest {

    private static final String TRACE_ID = "182474907b3f46a7e476102c5ef464c8";

    private final Sampler sampler = EventRootSampler.parentBased();

    @ParameterizedTest
    @EnumSource(SpanKind.class)
    @DisplayName("Không có cha: chỉ sự kiện (PRODUCER) được mở vết; job quét, /actuator, consumer lạ đều không")
    void shouldSampleOnlyProducerRoots(SpanKind kind) {
        assertThat(decide(Context.root(), kind)).isEqualTo(
                kind == SpanKind.PRODUCER ? SamplingDecision.RECORD_AND_SAMPLE : SamplingDecision.DROP);
    }

    @ParameterizedTest
    @EnumSource(SpanKind.class)
    @DisplayName("Có cha: theo đúng quyết định của bên gọi, kể cả với PRODUCER")
    void shouldFollowRemoteParent(SpanKind kind) {
        assertThat(decide(remoteParent(TraceFlags.getSampled()), kind)).isEqualTo(SamplingDecision.RECORD_AND_SAMPLE);
        assertThat(decide(remoteParent(TraceFlags.getDefault()), kind)).isEqualTo(SamplingDecision.DROP);
    }

    private SamplingDecision decide(Context parent, SpanKind kind) {
        return sampler.shouldSample(parent, TRACE_ID, "ten", kind, Attributes.empty(), List.of()).getDecision();
    }

    private static Context remoteParent(TraceFlags flags) {
        return Context.root().with(Span.wrap(
                SpanContext.createFromRemoteParent(TRACE_ID, "93050603ce1940ad", flags, TraceState.getDefault())));
    }
}
