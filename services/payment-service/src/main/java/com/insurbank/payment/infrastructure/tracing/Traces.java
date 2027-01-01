package com.insurbank.payment.infrastructure.tracing;

import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.propagation.Propagator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Chỗ duy nhất mà code của service gọi thư viện lần vết (ADR-0025). Spring cũng tự gọi nó: xem {@link TracingHandlerGuard}.
 *
 * <p><b>Không phương thức nào ném lỗi.</b> Lớp này được gọi ngay cạnh lệnh trừ tiền, bên trong transaction ghi outbox và
 * trong vòng gửi Kafka: một lỗi của việc quan sát mà lọt ra thì thành giao dịch hỏng.
 *
 * <p>Mã vết ({@code traceparent}, chuẩn W3C) sống trong luồng đang chạy. Giao việc qua DB là cắt thành hai luồng, nên mã
 * phải được lưu cạnh việc ({@link #forEvent}, {@link #current}) rồi người nhặt việc nối tiếp ({@link #resume}).
 */
@Component
public final class Traces {

    public static final String TRACEPARENT = "traceparent";
    static final String CORRELATION_ID = "correlation_id";

    /** Cờ ở cuối là hai chữ số hex bất kỳ: thư viện sinh cả {@code 03}, không chỉ {@code 01}. */
    private static final Pattern WELL_FORMED =
            Pattern.compile("(?!ff)[0-9a-f]{2}-(?!0{32})[0-9a-f]{32}-(?!0{16})[0-9a-f]{16}-[0-9a-f]{2}");

    private static final Logger log = LoggerFactory.getLogger(Traces.class);

    private final Tracer tracer;
    private final Propagator propagator;
    private final Clock clock;

    public Traces(Tracer tracer, Propagator propagator, Clock clock) {
        this.tracer = tracer;
        this.propagator = propagator;
        this.clock = clock;
    }

    /** Mã vết của span hiện tại, kể cả khi span không được ghi; rỗng nếu không có span nào. */
    public Optional<String> current() {
        return quietly(Optional.empty(), () -> {
            Span span = tracer.currentSpan();
            return span == null ? Optional.empty() : traceparentOf(span);
        });
    }

    /**
     * Mã vết để lưu cạnh một sự kiện. Đang trong một vết được ghi thì dùng vết đó; không thì sự kiện này mở một vết mới,
     * vì nó là khởi đầu của một giao dịch (job phát kỳ phí, job đối soát chốt một khoản).
     */
    public Optional<String> forEvent(String eventType, Map<String, String> tags) {
        return quietly(Optional.empty(), () -> {
            Span current = tracer.currentSpan();
            if (isRecorded(current)) {
                return traceparentOf(current);
            }
            Span.Builder root = tracer.spanBuilder().setNoParent().name(eventType).kind(Span.Kind.PRODUCER)
                    .tag("event.type", eventType);
            tags.forEach(root::tag);
            Span span = root.start();
            span.end();
            return traceparentOf(span);
        });
    }

    /**
     * Mở span nối tiếp mã đã lưu, tính từ lúc việc được giao. Mã thiếu hay hỏng thì không mở gì: phải tự kiểm định dạng,
     * vì gặp mã hỏng thì thư viện lặng lẽ mở một vết mới.
     */
    public PendingSpan resume(String stored, String name, Span.Kind kind, Instant startedAt) {
        if (stored == null || !WELL_FORMED.matcher(stored).matches()) {
            return new PendingSpan(null);
        }
        return new PendingSpan(quietly(null, () -> propagator.extract(Map.of(TRACEPARENT, stored), Map::get)
                .name(name)
                .kind(kind)
                .startTimestamp(micros(startedAt), TimeUnit.MICROSECONDS)
                .start()));
    }

    /** Ghi một việc đã xong làm con của span hiện tại. Gọi sau khi đã có kết quả: việc ghi không thể đổi kết quả đó. */
    public void finished(String name, Duration took, Map<String, String> tags) {
        quietly(null, () -> {
            Span current = tracer.currentSpan();
            if (!isRecorded(current)) {
                return null;
            }
            Instant end = clock.instant();
            Span.Builder child = tracer.spanBuilder().setParent(current.context()).name(name).kind(Span.Kind.CLIENT)
                    .startTimestamp(micros(end.minus(took)), TimeUnit.MICROSECONDS);
            tags.forEach(child::tag);
            child.start().end(micros(end), TimeUnit.MICROSECONDS);
            return null;
        });
    }

    /** Gắn thẻ vào span hiện tại. Thẻ phải có trong {@link AllowlistedSpanExporter#ALLOWED_TAGS}, không thì bị bỏ. */
    public void tag(String key, String value) {
        quietly(null, () -> {
            Span current = tracer.currentSpan();
            return isRecorded(current) ? current.tag(key, value) : null;
        });
    }

    /** Đặt mã nghiệp vụ cho log và cho span hiện tại. Dùng trong {@code try}: đóng lại thì log thôi mang mã. */
    public MDC.MDCCloseable correlate(String correlationId) {
        tag(CORRELATION_ID, correlationId);
        return MDC.putCloseable(CORRELATION_ID, correlationId);
    }

    private Optional<String> traceparentOf(Span span) {
        Map<String, String> carrier = new HashMap<>();
        propagator.inject(span.context(), carrier, Map::put);
        return Optional.ofNullable(carrier.get(TRACEPARENT));
    }

    private static boolean isRecorded(Span span) {
        return span != null && Boolean.TRUE.equals(span.context().sampled());
    }

    private static long micros(Instant instant) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, instant);
    }

    /** LinkageError: hai thư viện lệch phiên bản chỉ lộ ra lúc gọi, và cũng không được làm hỏng giao dịch. */
    private static <T> T quietly(T fallback, Supplier<T> action) {
        try {
            return action.get();
        } catch (RuntimeException | LinkageError e) {
            log.warn("Không ghi được vết, giao dịch không bị ảnh hưởng ({})", e.getClass().getSimpleName());
            return fallback;
        }
    }

    /** Một span đang chờ kết quả. Không gọi {@link #end} thì nó không bao giờ được xuất. */
    public final class PendingSpan {

        private final Span span;

        private PendingSpan(Span span) {
            this.span = span;
        }

        /** Mã để gửi cho bên nhận, rỗng nếu không mở được span. */
        public Optional<String> traceparent() {
            return span == null ? Optional.empty() : quietly(Optional.empty(), () -> traceparentOf(span));
        }

        public void end(Map<String, String> tags) {
            if (span == null) {
                return;
            }
            quietly(null, () -> {
                tags.forEach(span::tag);
                span.end();
                return null;
            });
        }
    }
}
