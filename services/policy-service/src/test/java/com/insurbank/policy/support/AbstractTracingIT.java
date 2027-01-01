package com.insurbank.policy.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.policy.infrastructure.outbox.OutboxRelay;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Nền cho IT về lần vết: {@code @SpringBootTest} mặc định tắt lần vết, ở đây bật lại và gom span vào bộ nhớ, sau bộ lọc
 * thẻ. Mọi lớp con dùng chung một Spring context.
 */
@AutoConfigureObservability(metrics = false)
@Import(AbstractTracingIT.Collector.class)
public abstract class AbstractTracingIT extends AbstractKafkaIT {

    protected static final String TRACED_PAYMENT_SUCCEEDED = "traced.payment-succeeded";
    protected static final String TRACED_PAYMENT_FAILED = "traced.payment-failed";

    static {
        addTopic(TRACED_PAYMENT_SUCCEEDED, "PaymentSucceeded");
        addTopic(TRACED_PAYMENT_FAILED, "PaymentFailed");
    }

    /** Topic và group riêng: context của các IT khác còn sống trong cache, và listener của chúng không ghi vết. */
    @DynamicPropertySource
    static void ownTopics(DynamicPropertyRegistry registry) {
        registry.add("insurbank.kafka.topics.payment-succeeded", () -> TRACED_PAYMENT_SUCCEEDED);
        registry.add("insurbank.kafka.topics.payment-failed", () -> TRACED_PAYMENT_FAILED);
        registry.add("spring.kafka.consumer.group-id", () -> "policy-service-tracing");
    }

    @Autowired
    protected OutboxRelay relay;

    @Autowired
    protected TransactionTemplate tx;

    @Autowired
    protected FailingSpans failing;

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

    /** Mã vết như một service khác gửi sang. */
    protected static String newTraceparent() {
        String hex = UUID.randomUUID().toString().replace("-", "");
        return "00-" + hex + "-" + hex.substring(0, 16) + "-01";
    }

    protected List<SpanData> consumerSpansOf(String traceparent) {
        return spans().stream()
                .filter(span -> span.getTraceId().equals(traceIdOf(traceparent)) && span.getKind() == SpanKind.CONSUMER)
                .toList();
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

        @Bean
        static FailingSpans failingSpans() {
            return new FailingSpans();
        }
    }
}
