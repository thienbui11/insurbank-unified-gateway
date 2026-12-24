package com.insurbank.policy.infrastructure.messaging;

import com.insurbank.policy.application.port.in.InconsistentPaymentResultException;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.avro.specific.SpecificRecord;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.Serializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.kafka.config.ContainerCustomizer;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties.AssignmentCommitOption;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.support.serializer.DelegatingByTypeSerializer;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * Chính sách lỗi cho mọi Kafka consumer của Policy Service. Spring Boot tự gắn bean {@link DefaultErrorHandler} này
 * vào listener container factory mặc định.
 *
 * <table>
 *   <caption>Phân loại lỗi</caption>
 *   <tr><th>Lỗi</th><th>Xử lý</th><th>Vì sao</th></tr>
 *   <tr><td>Tạm thời: xung đột optimistic lock, DB chậm, lỗi không lường trước</td>
 *       <td>Retry vô hạn, backoff mũ 1 s → 60 s</td>
 *       <td>Một kết quả thu tiền không được tự biến mất (tiền đã di chuyển); partition đứng chờ giữ đúng thứ tự theo hợp đồng, consumer lag
 *       là tín hiệu cảnh báo</td></tr>
 *   <tr><td>Message hỏng: không deserialize được, {@link InvalidMessageException},
 *       {@link InconsistentPaymentResultException} (sự kiện không khớp kỳ phí)</td>
 *       <td>Không retry, gửi sang {@code <topic>.DLT}</td>
 *       <td>Giao lại cũng sai; DLT giữ lại để điều tra và phát lại sau khi sửa</td></tr>
 * </table>
 *
 * <p>Không retry bên trong use case: giao lại cả message là an toàn vì use case idempotent (inbox cùng transaction
 * với thay đổi).
 */
@Configuration(proxyBeanMethods = false)
public class KafkaConsumerConfig {

    public static final String DLT_SUFFIX = ".DLT";

    private static final Logger log = LoggerFactory.getLogger(KafkaConsumerConfig.class);

    /**
     * Hai tùy chỉnh cho mọi listener container.
     *
     * <p><b>Chỉ được có một bean {@link ContainerCustomizer}.</b> Spring Boot lấy bean này bằng {@code getIfUnique()}:
     * có hai bean thì nó bỏ qua cả hai, không báo lỗi.
     *
     * <p><b>1. Consumer chạy trên luồng thường</b>, dù HTTP chạy luồng ảo ({@code spring.threads.virtual.enabled}).
     * Kafka client ghi log bên trong phương thức {@code synchronized} khi rebalance. Trên Java 21, luồng ảo chờ khóa
     * log ở đó giữ luôn luồng mang (carrier); luồng ảo kế tiếp được cấp khóa thì không còn luồng mang để chạy. Số luồng
     * mang bằng số CPU nên chỉ vài consumer là cả pod đứng, kể cả HTTP. Consumer ít và sống suốt đời pod nên luồng ảo
     * cũng không có lợi gì. Java 24 trở lên (JEP 491) hết lỗi này.
     *
     * <p><b>2. Commit offset đầu tiên ngay khi được giao partition</b> (ADR-0018). kafka-exporter bỏ qua topic mà group
     * chưa commit lần nào, nên message đầu tiên bị thử lại mãi sẽ không làm cảnh báo nào bật. Spring Kafka chỉ commit cho
     * partition chưa có offset, tại vị trí hiện tại; {@code auto-offset-reset: earliest} nên đó là đầu partition, không bỏ
     * sót message nào.
     */
    @Bean
    ContainerCustomizer<Object, Object, ConcurrentMessageListenerContainer<Object, Object>> listenerContainerCustomizer() {
        SimpleAsyncTaskExecutor platformThreads = new SimpleAsyncTaskExecutor("kafka-");
        return container -> {
            container.getContainerProperties().setListenerTaskExecutor(platformThreads);
            container.getContainerProperties().setAssignmentCommitOption(AssignmentCommitOption.ALWAYS);
        };
    }

    @Bean
    DefaultErrorHandler kafkaErrorHandler(
            KafkaProperties kafkaProperties,
            ObjectProvider<SslBundles> sslBundles,
            @Value("${insurbank.kafka.retry.initial-interval-ms:1000}") long initialIntervalMs,
            @Value("${insurbank.kafka.retry.max-interval-ms:60000}") long maxIntervalMs) {
        // Partition -1: để Kafka chọn partition theo key, DLT không bắt buộc có cùng số partition với topic gốc
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(
                deadLetterTemplate(kafkaProperties, sslBundles.getIfAvailable()),
                (record, ex) -> new TopicPartition(record.topic() + DLT_SUFFIX, -1));

        // Không đặt maxAttempts / maxElapsedTime: mặc định là vô hạn
        ExponentialBackOff backOff = new ExponentialBackOff(initialIntervalMs, 2.0);
        backOff.setMaxInterval(maxIntervalMs);

        DefaultErrorHandler handler = new DefaultErrorHandler(recoverer, backOff);
        // DeserializationException đã nằm trong danh sách không retry mặc định của Spring Kafka
        handler.addNotRetryableExceptions(InvalidMessageException.class, InconsistentPaymentResultException.class);
        handler.setRetryListeners((record, ex, attempt) -> log.warn(
                "Xử lý {}-{}@{} lỗi lần {}, sẽ giao lại: {}",
                record.topic(), record.partition(), record.offset(), attempt, rootMessage(ex)));
        return handler;
    }

    /**
     * Producer riêng cho DLT. Message không deserialize được thì Spring Kafka đưa ra byte gốc: chuyển nguyên
     * ({@link ByteArraySerializer}), vẫn là wire format Confluent nên đọc lại được bằng schema id gốc. Message đọc
     * được nhưng dữ liệu sai thì serialize lại bằng Avro, subject {@code <topic>.DLT-value} (local tự đăng ký,
     * production đăng ký qua CI như mọi subject khác).
     *
     * <p>Không khai báo thành bean: một {@code KafkaTemplate} bean thứ hai sẽ làm Spring Boot bỏ template mặc định
     * mà OutboxRelay đang dùng.
     */
    private static KafkaTemplate<String, Object> deadLetterTemplate(KafkaProperties properties, SslBundles sslBundles) {
        Map<String, Object> config = new HashMap<>(properties.buildProducerProperties(sslBundles));
        config.remove(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG);
        config.remove(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG);
        Map<Class<?>, Serializer<?>> byType = new LinkedHashMap<>();
        byType.put(byte[].class, new ByteArraySerializer());
        byType.put(SpecificRecord.class, new KafkaAvroSerializer());
        DefaultKafkaProducerFactory<String, Object> factory = new DefaultKafkaProducerFactory<>(
                config, new StringSerializer(), new DelegatingByTypeSerializer(byType, true));
        return new KafkaTemplate<>(factory);
    }

    private static String rootMessage(Throwable ex) {
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }
}
