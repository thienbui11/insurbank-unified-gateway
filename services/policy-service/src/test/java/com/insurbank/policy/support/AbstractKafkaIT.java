package com.insurbank.policy.support;

import static com.insurbank.policy.support.EventContracts.contract;
import static org.awaitility.Awaitility.await;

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
import org.apache.avro.specific.SpecificRecord;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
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
 * <p>Hợp đồng đăng ký sẵn từ file {@code .avsc}, giống production ({@code auto.register.schemas=false}). Listener chạy
 * thật; OutboxRelay bật nhưng scheduler không tự chạy (chu kỳ 1 giờ), test gọi {@code relayPending()} trực tiếp.
 */
public abstract class AbstractKafkaIT extends AbstractPolicyIT {

    protected static final String PREMIUM_DUE = "insurbank.policy.premium-due.v1";
    protected static final String CLAIM_APPROVED = "insurbank.claim.approved.v1";
    protected static final String PAYMENT_SUCCEEDED = "insurbank.payment.succeeded.v1";
    protected static final String PAYMENT_FAILED = "insurbank.payment.failed.v1";
    protected static final String DLT = ".DLT";
    protected static final String CONSUMER_GROUP = "policy-service";

    private static final int PARTITIONS = 3;
    private static final String REGISTRY_SCOPE = "policy-it";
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
    }

    /** Gửi như Payment Service: Avro, key = policyId, header event_id + correlation_id. */
    protected void publish(String topic, String key, SpecificRecord event, String eventId) {
        publishAvro(topic, key, event, Map.of("event_id", eventId, "correlation_id", "corr-" + eventId));
    }

    protected void publishAvro(String topic, String key, SpecificRecord event, Map<String, String> headers) {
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

    protected static Deserializer<Object> avroDeserializer() {
        KafkaAvroDeserializer deserializer = new KafkaAvroDeserializer();
        deserializer.configure(Map.of("schema.registry.url", REGISTRY_URL, "specific.avro.reader", true), false);
        return deserializer;
    }

    /** Đọc toàn bộ topic từ đầu tới end offset tại thời điểm gọi. */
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

    protected static List<TopicPartition> partitions(String topic) {
        return IntStream.range(0, PARTITIONS).mapToObj(p -> new TopicPartition(topic, p)).toList();
    }

    protected static String header(ConsumerRecord<?, ?> record, String name) {
        Header h = record.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private static Map<String, Object> producerConfig() {
        return Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(), ProducerConfig.ACKS_CONFIG, "all");
    }

    private static Admin admin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()));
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
            admin.createTopics(Stream.of(PREMIUM_DUE, CLAIM_APPROVED, PAYMENT_SUCCEEDED, PAYMENT_SUCCEEDED + DLT,
                                    PAYMENT_FAILED, PAYMENT_FAILED + DLT)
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
            registry.register(CLAIM_APPROVED + "-value", contract("ClaimApproved"));
            registry.register(PAYMENT_SUCCEEDED + "-value", contract("PaymentSucceeded"));
            registry.register(PAYMENT_SUCCEEDED + DLT + "-value", contract("PaymentSucceeded"));
            registry.register(PAYMENT_FAILED + "-value", contract("PaymentFailed"));
            registry.register(PAYMENT_FAILED + DLT + "-value", contract("PaymentFailed"));
        } catch (Exception e) {
            throw new IllegalStateException("Không đăng ký được schema", e);
        }
    }
}
