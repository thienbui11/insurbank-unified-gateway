package com.insurbank.payment.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.payment.infrastructure.outbox.OutboxRelay;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Nền cho IT về lần vết: {@code @SpringBootTest} mặc định tắt lần vết, ở đây bật lại và gom span vào bộ nhớ, sau bộ lọc
 * thẻ. Mọi lớp con dùng chung một Spring context.
 */
@AutoConfigureObservability(metrics = false)
@Import(AbstractTracingIT.Collector.class)
public abstract class AbstractTracingIT extends AbstractKafkaIT {

    @Autowired
    protected OutboxRelay relay;

    @Autowired
    protected TransactionTemplate tx;

    @Autowired
    private CollectedSpans collected;

    @Autowired
    private SdkTracerProvider tracerProvider;

    /** Mọi span đã kết thúc tới lúc gọi. Các test dùng chung danh sách: luôn lọc theo mã của riêng mình. */
    protected List<SpanData> spans() {
        assertThat(tracerProvider.forceFlush().join(5, TimeUnit.SECONDS).isSuccess()).isTrue();
        return collected.all();
    }

    protected List<SpanData> spansTagged(String key, String value) {
        return spans().stream().filter(span -> value.equals(tag(span, key))).toList();
    }

    protected static String tag(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    protected static String traceIdOf(String traceparent) {
        return traceparent.split("-")[1];
    }

    protected static String spanIdOf(String traceparent) {
        return traceparent.split("-")[2];
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Collector {
        @Bean
        CollectedSpans collectedSpans() {
            return new CollectedSpans();
        }
    }
}
