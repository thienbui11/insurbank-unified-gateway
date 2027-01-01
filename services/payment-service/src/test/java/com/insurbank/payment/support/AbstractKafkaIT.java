package com.insurbank.payment.support;

import static com.insurbank.payment.support.EventContracts.contract;
import static org.awaitility.Awaitility.await;

import com.insurbank.events.v1.ClaimApproved;
import com.insurbank.events.v1.PremiumDue;
import io.confluent.kafka.schemaregistry.client.SchemaRegistryClient;
import io.confluent.kafka.schemaregistry.testutil.MockSchemaRegistry;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import io.confluent.kafka.serializers.KafkaAvroSerializer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.Deserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Nền cho IT có Kafka thật (Testcontainers) và Schema Registry giả trong bộ nhớ ({@code mock://}).
 *
 * <p>Hợp đồng đăng ký sẵn từ file {@code .avsc}, giống production ({@code auto.register.schemas=false}). Listener
 * {@code PremiumDueConsumer} và {@code ClaimApprovedConsumer} chạy thật; OutboxRelay bật nhưng scheduler không tự chạy
 * (chu kỳ 1 giờ), test gọi {@code relayPending()} trực tiếp để kết quả không phụ thuộc thời điểm.
 */
public abstract class AbstractKafkaIT extends AbstractPaymentIT {

    protected static final String PREMIUM_DUE = "insurbank.policy.premium-due.v1";
    protected static final String PREMIUM_DUE_DLT = PREMIUM_DUE + ".DLT";
    protected static final String CLAIM_APPROVED = "insurbank.claim.approved.v1";
    protected static final String CLAIM_APPROVED_DLT = CLAIM_APPROVED + ".DLT";
    protected static final String PAYMENT_SUCCEEDED = "insurbank.payment.succeeded.v1";
    protected static final String PAYMENT_FAILED = "insurbank.payment.failed.v1";
    protected static final String CONSUMER_GROUP = "payment-service";

    private static final int PARTITIONS = 3;
    private static final String REGISTRY_SCOPE = "payment-it";
    private static final String REGISTRY_URL = "mock://" + REGISTRY_SCOPE;

    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka-native:3.8.0");

    static {
        KAFKA.start();
        createTopics();
        registerSchemas();
    }

    @DynamicPropertySource
    static void kafkaProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.kafka.properties.schema.registry.url", () -> REGISTRY_URL);
        registry.add("insurbank.kafka.listeners.auto-startup", () -> "true");
        registry.add("insurbank.kafka.retry.initial-interval-ms", () -> "200");
        registry.add("insurbank.kafka.retry.max-interval-ms", () -> "1000");
        registry.add("insurbank.outbox.relay.enabled", () -> "true");
        registry.add("insurbank.outbox.relay.batch-size", () -> "10");
    }

    // ------------------------------------------------------------------ gửi

    /** Gửi như Policy Service: Avro, key = policyId, header event_id (+ correlation_id). */
    protected void publishPremiumDue(PremiumDue event, String correlationId) {
        Map<String, String> headers = correlationId == null
                ? Map.of("event_id", event.getEventId().toString())
                : Map.of("event_id", event.getEventId().toString(), "correlation_id", correlationId);
        publishAvro(PREMIUM_DUE, event.getPolicyId().toString(), event, headers);
    }

    /** Gửi như Policy Service (OutboxRelay): Avro, key = policyId, header event_id. */
    protected void publishClaimApproved(ClaimApproved event) {
        publishAvro(CLAIM_APPROVED, event.getPolicyId().toString(), event, Map.of("event_id", event.getEventId().toString()));
    }

    protected void publishAvro(String topic, String key, Object event, Map<String, String> headers) {
        ProducerRecord<String, Object> record = new ProducerRecord<>(topic, key, event);
        headers.forEach((name, value) -> record.headers().add(name, value.getBytes(StandardCharsets.UTF_8)));
        KafkaAvroSerializer serializer = new KafkaAvroSerializer();
        serializer.configure(Map.of(
                "schema.registry.url", REGISTRY_URL,
                "auto.register.schemas", false,
                "avro.remove.java.properties", true), false);
        try (KafkaProducer<String, Object> producer =
                new KafkaProducer<>(producerConfig(), new StringSerializer(), serializer)) {
            producer.send(record).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected void publishRaw(String topic, String key, byte[] value) {
        try (KafkaProducer<String, byte[]> producer =
                new KafkaProducer<>(producerConfig(), new StringSerializer(), new ByteArraySerializer())) {
            producer.send(new ProducerRecord<>(topic, key, value)).get();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ đọc

    protected static Deserializer<Object> avroDeserializer() {
        KafkaAvroDeserializer deserializer = new KafkaAvroDeserializer();
        deserializer.configure(Map.of("schema.registry.url", REGISTRY_URL, "specific.avro.reader", true), false);
        return deserializer;
    }

    /** Đọc toàn bộ topic từ đầu tới end offset tại thời điểm gọi (mọi message đã được ack đều có mặt). */
    protected <V> List<ConsumerRecord<String, V>> readAll(String topic, Deserializer<V> valueDeserializer) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        List<ConsumerRecord<String, V>> records = new ArrayList<>();
        try (KafkaConsumer<String, V> consumer =
                new KafkaConsumer<>(config, new StringDeserializer(), valueDeserializer)) {
            List<TopicPartition> partitions = partitions(topic);
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            Map<TopicPartition, Long> end = consumer.endOffsets(partitions);
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (partitions.stream().anyMatch(tp -> consumer.position(tp) < end.get(tp))) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("Không đọc hết " + topic + " trong 30 s");
                }
                consumer.poll(Duration.ofMillis(200)).forEach(records::add);
            }
        }
        return records;
    }

    /** Chờ tới khi có message thỏa điều kiện trên topic (đọc lại từ đầu mỗi lần). */
    protected <V> ConsumerRecord<String, V> awaitRecord(
            String topic, Deserializer<V> valueDeserializer, Predicate<ConsumerRecord<String, V>> match) {
        List<ConsumerRecord<String, V>> found = new ArrayList<>();
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(500)).until(() -> {
            found.clear();
            readAll(topic, valueDeserializer).stream().filter(match).forEach(found::add);
            return !found.isEmpty();
        });
        return found.getFirst();
    }

    /** Chờ consumer group của Payment commit offset tới cuối topic: mọi message đã xử lý xong (hoặc đã vào DLT). */
    protected void awaitConsumerCaughtUp(String topic) {
        try (Admin admin = admin()) {
            await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(300)).until(() -> {
                Map<TopicPartition, OffsetAndMetadata> committed =
                        admin.listConsumerGroupOffsets(CONSUMER_GROUP).partitionsToOffsetAndMetadata().get();
                Map<TopicPartition, OffsetSpec> latest = new HashMap<>();
                partitions(topic).forEach(tp -> latest.put(tp, OffsetSpec.latest()));
                return admin.listOffsets(latest).all().get().entrySet().stream().allMatch(e -> {
                    long endOffset = e.getValue().offset();
                    OffsetAndMetadata c = committed.get(e.getKey());
                    return endOffset == 0 || (c != null && c.offset() >= endOffset);
                });
            });
        }
    }

    /** Offset đã commit của consumer group. Partition chưa commit lần nào thì không có mặt. */
    protected static Map<TopicPartition, Long> committedOffsets() {
        try (Admin admin = admin()) {
            Map<TopicPartition, Long> offsets = new HashMap<>();
            admin.listConsumerGroupOffsets(CONSUMER_GROUP).partitionsToOffsetAndMetadata().get().forEach((tp, committed) -> {
                if (committed != null) {
                    offsets.put(tp, committed.offset());
                }
            });
            return offsets;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Số message chưa commit của từng partition, bỏ partition đã xong: đúng cách kafka-exporter tính lag. */
    protected static Map<TopicPartition, Long> committedLag(String topic) {
        Map<TopicPartition, Long> committed = committedOffsets();
        Map<TopicPartition, OffsetSpec> latest = new HashMap<>();
        partitions(topic).forEach(tp -> latest.put(tp, OffsetSpec.latest()));
        try (Admin admin = admin()) {
            Map<TopicPartition, Long> lag = new HashMap<>();
            admin.listOffsets(latest).all().get().forEach((tp, end) -> {
                long behind = end.offset() - committed.getOrDefault(tp, 0L);
                if (behind > 0) {
                    lag.put(tp, behind);
                }
            });
            return lag;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    protected static String header(ConsumerRecord<?, ?> record, String name) {
        Header h = record.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    protected static boolean anyHeaderContains(ConsumerRecord<?, ?> record, String text) {
        for (Header h : record.headers()) {
            if (h.value() != null && new String(h.value(), StandardCharsets.UTF_8).contains(text)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ hạ tầng

    private static Map<String, Object> producerConfig() {
        return Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(), ProducerConfig.ACKS_CONFIG, "all");
    }

    private static Admin admin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()));
    }

    protected static List<TopicPartition> partitions(String topic) {
        return IntStream.range(0, PARTITIONS).mapToObj(p -> new TopicPartition(topic, p)).toList();
    }

    /** Tạo thêm topic riêng (kèm {@code .DLT}) cho lớp IT cần listener của chính nó, không tranh message với context khác. */
    protected static void addTopic(String topic, String contractName) {
        List<String> names = List.of(topic, topic + ".DLT");
        try (Admin admin = admin()) {
            admin.createTopics(names.stream().map(t -> new NewTopic(t, PARTITIONS, (short) 1)).toList()).all().get();
            for (String name : names) {
                MockSchemaRegistry.getClientForScope(REGISTRY_SCOPE).register(name + "-value", contract(contractName));
            }
        } catch (Exception e) {
            throw new IllegalStateException("Không tạo được topic " + topic, e);
        }
    }

    private static void createTopics() {
        try (Admin admin = admin()) {
            admin.createTopics(Stream.of(
                                    PREMIUM_DUE, PREMIUM_DUE_DLT, CLAIM_APPROVED, CLAIM_APPROVED_DLT, PAYMENT_SUCCEEDED,
                                    PAYMENT_FAILED)
                            .map(t -> new NewTopic(t, PARTITIONS, (short) 1))
                            .toList())
                    .all()
                    .get();
        } catch (Exception e) {
            throw new IllegalStateException("Không tạo được topic", e);
        }
    }

    private static void registerSchemas() {
        SchemaRegistryClient registry = MockSchemaRegistry.getClientForScope(REGISTRY_SCOPE);
        try {
            registry.register(PREMIUM_DUE + "-value", contract("PremiumDue"));
            registry.register(PREMIUM_DUE_DLT + "-value", contract("PremiumDue"));
            registry.register(CLAIM_APPROVED + "-value", contract("ClaimApproved"));
            registry.register(CLAIM_APPROVED_DLT + "-value", contract("ClaimApproved"));
            registry.register(PAYMENT_SUCCEEDED + "-value", contract("PaymentSucceeded"));
            registry.register(PAYMENT_FAILED + "-value", contract("PaymentFailed"));
        } catch (Exception e) {
            throw new IllegalStateException("Không đăng ký được schema", e);
        }
    }
}
