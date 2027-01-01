package com.insurbank.payment.infrastructure.tracing;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.data.LinkData;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import io.opentelemetry.sdk.trace.samplers.SamplingResult;
import java.util.List;

/**
 * Chỉ một sự kiện nghiệp vụ được ghi vào outbox mới mở được vết. Job quét chạy khoảng 5 lần mỗi giây và gần như lượt nào
 * cũng rỗng: lấy mẫu theo tỷ lệ thì hơn 400.000 vết rác mỗi ngày che mất giao dịch thật.
 *
 * <p>Nhận ra sự kiện bằng loại span {@code PRODUCER}, không bằng tên: lúc lấy mẫu, span do Micrometer tạo chưa có tên.
 */
final class EventRootSampler implements Sampler {

    private EventRootSampler() {}

    /** Có cha thì theo quyết định của bên gọi, không có cha thì theo luật ở trên. */
    static Sampler parentBased() {
        return Sampler.parentBased(new EventRootSampler());
    }

    @Override
    public SamplingResult shouldSample(
            Context parent, String traceId, String name, SpanKind kind, Attributes attributes, List<LinkData> links) {
        return kind == SpanKind.PRODUCER ? SamplingResult.recordAndSample() : SamplingResult.drop();
    }

    @Override
    public String getDescription() {
        return "EventRootSampler";
    }
}
