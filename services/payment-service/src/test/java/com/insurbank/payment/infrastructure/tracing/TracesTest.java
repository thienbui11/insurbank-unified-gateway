package com.insurbank.payment.infrastructure.tracing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.insurbank.payment.infrastructure.tracing.Traces.PendingSpan;
import io.micrometer.tracing.Span;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.MDC;

class TracesTest {

    private static final String TRACE_ID = "182474907b3f46a7e476102c5ef464c8";
    private static final String STORED = "00-" + TRACE_ID + "-93050603ce1940ad-01";

    private final TracingHarness tracing = new TracingHarness();
    private final Traces traces = tracing.traces;

    @AfterEach
    void close() {
        tracing.close();
        MDC.clear();
    }

    @Test
    @DisplayName("Job quét ghi hai sự kiện: mỗi sự kiện một vết riêng, không dính vào lượt quét")
    void shouldOpenOneRootPerEventOutsideAnyTrace() {
        List<String> stored = tracing.inUnrecordedSpan(() -> List.of(
                traces.forEvent("PremiumDue", Map.of("installment_id", "a")).orElseThrow(),
                traces.forEvent("PremiumDue", Map.of("installment_id", "b")).orElseThrow()));

        assertThat(traceIdOf(stored.get(0))).isNotEqualTo(traceIdOf(stored.get(1)));
        assertThat(tracing.spans.all()).hasSize(2).allSatisfy(span -> {
            assertThat(span.getName()).isEqualTo("PremiumDue");
            assertThat(span.getParentSpanContext().isValid()).isFalse();
            assertThat(tag(span, "event.type")).isEqualTo("PremiumDue");
        });
        assertThat(tracing.spans.all()).extracting(span -> tag(span, "installment_id")).containsExactly("a", "b");
        assertThat(tracing.spans.all()).extracting(SpanData::getTraceId)
                .containsExactly(traceIdOf(stored.get(0)), traceIdOf(stored.get(1)));
    }

    @Test
    @DisplayName("Đang trong một vết được ghi: sự kiện thuộc vết đó, không mở thêm span")
    void shouldReuseRecordedTraceForEvent() {
        String stored = tracing.inRecordedTrace(() -> traces.forEvent("ClaimApproved", Map.of()).orElseThrow());

        assertThat(tracing.spans.all()).singleElement().satisfies(request -> {
            assertThat(request.getName()).isEqualTo("request");
            assertThat(stored).contains(request.getTraceId(), request.getSpanId());
        });
    }

    @Test
    @DisplayName("current(): có mã cả khi span không được ghi (để log vẫn tìm được), rỗng khi không có span")
    void shouldExposeCurrentTraceparent() {
        assertThat(traces.current()).isEmpty();
        assertThat(tracing.inUnrecordedSpan(traces::current)).hasValueSatisfying(v -> assertThat(sampled(v)).isFalse());
        assertThat(tracing.inRecordedTrace(traces::current)).hasValueSatisfying(v -> {
            assertThat(sampled(v)).isTrue();
            assertThat(v).hasSize(55); // = độ dài các cột traceparent
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"01", "03", "ff"})
    @DisplayName("Cờ của mã vết không phải lúc nào cũng là 01: thư viện đang dùng sinh 03")
    void shouldAcceptTraceparentWithRandomFlag(String flags) {
        PendingSpan pending = resume("00-" + TRACE_ID + "-93050603ce1940ad-" + flags, Instant.now());
        pending.end(Map.of());

        assertThat(pending.traceparent()).hasValueSatisfying(v -> assertThat(v).contains(TRACE_ID));
        assertThat(tracing.spans.all()).singleElement().satisfies(span -> {
            assertThat(span.getTraceId()).isEqualTo(TRACE_ID);
            assertThat(span.getParentSpanId()).isEqualTo("93050603ce1940ad");
        });
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
        "", "rac", "00-00000000000000000000000000000000-93050603ce1940ad-01",
        "00-182474907b3f46a7e476102c5ef464c8-0000000000000000-01",
        "ff-182474907b3f46a7e476102c5ef464c8-93050603ce1940ad-01",
        "00-182474907B3F46A7E476102C5EF464C8-93050603ce1940ad-01",
        "00-182474907b3f46a7e476102c5ef464c8-93050603ce1940ad-01-xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"
    })
    @DisplayName("Mã thiếu hay hỏng: không mở vết mới, không lỗi")
    void shouldIgnoreMalformedStoredTraceparent(String stored) {
        PendingSpan pending = resume(stored, Instant.now());
        pending.end(Map.of("attempts", "1"));

        assertThat(pending.traceparent()).isEmpty();
        assertThat(tracing.spans.all()).isEmpty();
    }

    @Test
    @DisplayName("Span mở mà không kết thúc (gửi lỗi) thì không được xuất")
    void shouldNotExportUnendedSpan() {
        assertThat(resume(STORED, Instant.now()).traceparent()).isPresent();
        assertThat(tracing.spans.all()).isEmpty();
    }

    @Test
    @DisplayName("Span đo từ lúc việc được giao, không phải từ lúc nhặt lên")
    void shouldMeasureFromStoredStart() {
        resume(STORED, Instant.now().minusSeconds(5)).end(Map.of("attempts", "2"));

        assertThat(tracing.spans.all()).singleElement().satisfies(span -> {
            assertThat(durationOf(span)).isBetween(Duration.ofSeconds(5), Duration.ofSeconds(10));
            assertThat(tag(span, "attempts")).isEqualTo("2");
        });
    }

    @Test
    @DisplayName("Việc vừa xong thành con của span hiện tại, đúng thời lượng")
    void shouldRecordFinishedWorkAsChild() {
        tracing.inRecordedTrace(() -> {
            traces.finished("bank.debit", Duration.ofMillis(300), Map.of("outcome", "approved"));
            return null;
        });

        SpanData request = tracing.spans.named("request").getFirst();
        assertThat(tracing.spans.named("bank.debit")).singleElement().satisfies(span -> {
            assertThat(span.getParentSpanId()).isEqualTo(request.getSpanId());
            assertThat(durationOf(span)).isEqualTo(Duration.ofMillis(300));
            assertThat(tag(span, "outcome")).isEqualTo("approved");
        });
    }

    @Test
    @DisplayName("Việc xong ngoài mọi vết (job đối soát): không ghi gì")
    void shouldNotRecordFinishedWorkOutsideATrace() {
        traces.finished("bank.inquire", Duration.ofMillis(3), Map.of());
        tracing.inUnrecordedSpan(() -> {
            traces.finished("bank.inquire", Duration.ofMillis(3), Map.of());
            return null;
        });
        assertThat(tracing.spans.all()).isEmpty();
    }

    @Test
    @DisplayName("correlate(): mã nghiệp vụ vào log, vào span hiện tại và mọi span mở bên trong; ra ngoài thì hết")
    void shouldTagSpansStartedUnderCorrelationId() {
        tracing.inRecordedTrace(() -> {
            try (MDC.MDCCloseable ignored = traces.correlate("CLM-2026-1")) {
                assertThat(MDC.get("correlation_id")).isEqualTo("CLM-2026-1");
                traces.finished("bank.credit", Duration.ofMillis(1), Map.of());
            }
            assertThat(MDC.get("correlation_id")).isNull();
            traces.finished("sau", Duration.ofMillis(1), Map.of());
            return null;
        });

        assertThat(tag(tracing.spans.named("request").getFirst(), "correlation_id")).isEqualTo("CLM-2026-1");
        assertThat(tag(tracing.spans.named("bank.credit").getFirst(), "correlation_id")).isEqualTo("CLM-2026-1");
        assertThat(tag(tracing.spans.named("sau").getFirst(), "correlation_id")).isNull();
    }

    @Test
    @DisplayName("Thư viện lần vết ném lỗi ở mọi chỗ: không lỗi nào lọt ra, mã nghiệp vụ vẫn có trong log")
    void shouldSwallowEveryTracerFailure() {
        for (Traces broken : List.of(TracingHarness.broken(), tracing.breakingLate())) {
            tracing.inRecordedTrace(() -> {
                assertThatCode(() -> {
                    broken.current();
                    broken.forEvent("PremiumDue", Map.of("installment_id", "a"));
                    PendingSpan pending = broken.resume(STORED, "outbox", Span.Kind.PRODUCER, Instant.now());
                    pending.traceparent();
                    pending.end(Map.of("attempts", "1"));
                    broken.finished("bank.debit", Duration.ofMillis(1), Map.of("outcome", "approved"));
                    broken.tag("ocr.job_id", "x");
                }).doesNotThrowAnyException();
                try (MDC.MDCCloseable ignored = broken.correlate("CLM-2026-1")) {
                    assertThat(MDC.get("correlation_id")).isEqualTo("CLM-2026-1");
                }
                return null;
            });
        }
        assertThat(TracingHarness.broken().forEvent("PremiumDue", Map.of())).isEqualTo(Optional.empty());
    }

    private PendingSpan resume(String stored, Instant startedAt) {
        return traces.resume(stored, "outbox PremiumDue", Span.Kind.PRODUCER, startedAt);
    }

    /** Chỉ bit cuối là "được lấy mẫu"; bit kế nói mã được sinh ngẫu nhiên. */
    private static boolean sampled(String traceparent) {
        return (Integer.parseInt(traceparent.split("-")[3], 16) & 1) == 1;
    }

    private static String traceIdOf(String traceparent) {
        return traceparent.split("-")[1];
    }

    private static String tag(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    private static Duration durationOf(SpanData span) {
        return Duration.ofNanos(span.getEndEpochNanos() - span.getStartEpochNanos());
    }
}
