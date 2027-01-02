package com.insurbank.payment.infrastructure.tracing;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.DelegatingSpanData;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * Lọc mọi span ngay trước khi rời service. Danh sách cho phép, không phải danh sách cấm: thẻ mới mà quên khai thì mất thẻ
 * chứ không lộ dữ liệu. Thư viện tự ghi URL đầy đủ (có mã tài khoản) và nguyên thông điệp lỗi (có thể có tham số SQL).
 */
final class AllowlistedSpanExporter implements SpanExporter {

    static final String EXCEPTION = "exception";

    /** Không thêm số tài khoản, customer_ref, số tiền, số hóa đơn hay thông điệp lỗi vào đây. */
    static final Set<String> ALLOWED_TAGS = Set.of(
            "method", "uri", "status", "outcome", EXCEPTION,
            "messaging.source.name", "messaging.kafka.consumer.group",
            "messaging.kafka.source.partition", "messaging.kafka.message.offset",
            "event.type", "attempts", "correlation_id", "installment_id", "ocr.job_id");

    private static final AttributeKey<String> EXCEPTION_TYPE = AttributeKey.stringKey("exception.type");

    private final SpanExporter delegate;

    AllowlistedSpanExporter(SpanExporter delegate) {
        this.delegate = delegate;
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        return delegate.export(spans.stream().<SpanData>map(Cleaned::new).toList());
    }

    @Override
    public CompletableResultCode flush() {
        return delegate.flush();
    }

    @Override
    public CompletableResultCode shutdown() {
        return delegate.shutdown();
    }

    private static final class Cleaned extends DelegatingSpanData {

        private final Attributes attributes;

        Cleaned(SpanData span) {
            super(span);
            AttributesBuilder kept = span.getAttributes().toBuilder()
                    .removeIf(key -> !ALLOWED_TAGS.contains(key.getKey()));
            span.getEvents().stream()
                    .map(event -> event.getAttributes().get(EXCEPTION_TYPE))
                    .filter(type -> type != null)
                    .findFirst()
                    .ifPresent(type -> kept.put(EXCEPTION, type.substring(type.lastIndexOf('.') + 1)));
            this.attributes = kept.build();
        }

        /** tracestate do bên gọi tự đặt nội dung: không đi tiếp. */
        @Override
        public SpanContext getSpanContext() {
            return withoutTraceState(super.getSpanContext());
        }

        @Override
        public SpanContext getParentSpanContext() {
            return withoutTraceState(super.getParentSpanContext());
        }

        private static SpanContext withoutTraceState(SpanContext context) {
            return context.getTraceState().isEmpty() ? context : SpanContext.create(
                    context.getTraceId(), context.getSpanId(), context.getTraceFlags(), TraceState.getDefault());
        }

        @Override
        public Attributes getAttributes() {
            return attributes;
        }

        @Override
        public int getTotalAttributeCount() {
            return attributes.size();
        }

        @Override
        public List<EventData> getEvents() {
            return List.of();
        }

        @Override
        public int getTotalRecordedEvents() {
            return 0;
        }

        @Override
        public StatusData getStatus() {
            return StatusData.create(super.getStatus().getStatusCode(), "");
        }
    }
}
