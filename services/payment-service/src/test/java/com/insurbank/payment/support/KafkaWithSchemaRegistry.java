package com.insurbank.payment.support;

import io.confluent.kafka.schemaregistry.client.CachedSchemaRegistryClient;
import io.confluent.kafka.schemaregistry.client.SchemaRegistryClient;
import io.confluent.kafka.serializers.KafkaAvroDeserializer;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;

/**
 * Kafka kèm Confluent Schema Registry thật, cho test về việc chọn schema khi gửi. Tách khỏi Kafka của
 * {@link AbstractKafkaIT}: ở đó schema id do registry giả cấp, trộn hai loại id trên một topic thì đọc sai.
 *
 * <p>Mỗi topic một partition để đọc lại đơn giản. Container sống tới hết lượt chạy, như các container khác của IT.
 */
public final class KafkaWithSchemaRegistry {

    private final Network network = Network.newNetwork();
    private final KafkaContainer kafka = new KafkaContainer("apache/kafka-native:3.8.0")
            .withNetwork(network)
            .withListener("kafka:19092");
    private final GenericContainer<?> schemaRegistry = new GenericContainer<>("confluentinc/cp-schema-registry:7.9.1")
            .withNetwork(network)
            .withEnv("SCHEMA_REGISTRY_HOST_NAME", "schema-registry")
            .withEnv("SCHEMA_REGISTRY_LISTENERS", "http://0.0.0.0:8081")
            .withEnv("SCHEMA_REGISTRY_KAFKASTORE_BOOTSTRAP_SERVERS", "PLAINTEXT://kafka:19092")
            .withEnv("SCHEMA_REGISTRY_SCHEMA_COMPATIBILITY_LEVEL", "full") // ADR-0019, như infra/docker/docker-compose.yml
            .withEnv("SCHEMA_REGISTRY_HEAP_OPTS", "-Xms64m -Xmx256m")
            .withExposedPorts(8081)
            .dependsOn(kafka)
            .waitingFor(Wait.forHttp("/subjects").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)));
    private final SchemaRegistryClient registry;
    private final KafkaAvroDeserializer deserializer;

    private KafkaWithSchemaRegistry(String... topics) {
        schemaRegistry.start();
        registry = new CachedSchemaRegistryClient(registryUrl(), 100);
        deserializer = new KafkaAvroDeserializer(registry);
        deserializer.configure(Map.of("schema.registry.url", registryUrl(), "specific.avro.reader", true), false);
        try (Admin admin = Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers()))) {
            admin.createTopics(Stream.of(topics).map(t -> new NewTopic(t, 1, (short) 1)).toList()).all().get();
        } catch (Exception e) {
            throw new IllegalStateException("Không tạo được topic", e);
        }
    }

    public static KafkaWithSchemaRegistry start(String... topics) {
        return new KafkaWithSchemaRegistry(topics);
    }

    public String bootstrapServers() {
        return kafka.getBootstrapServers();
    }

    public String registryUrl() {
        return "http://" + schemaRegistry.getHost() + ":" + schemaRegistry.getMappedPort(8081);
    }

    public SchemaRegistryClient registry() {
        return registry;
    }

    /** Subject của value theo TopicNameStrategy mặc định. */
    public static String subject(String topic) {
        return topic + "-value";
    }

    /** Message đầu tiên có {@code key} trên topic, đọc từ đầu; quá {@code timeout} thì báo lỗi. */
    public ConsumerRecord<String, byte[]> awaitRecord(String topic, String key, Duration timeout) {
        Map<String, Object> config = Map.of(
                ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers(),
                ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        try (KafkaConsumer<String, byte[]> consumer =
                new KafkaConsumer<>(config, new StringDeserializer(), new ByteArrayDeserializer())) {
            List<TopicPartition> partitions = List.of(new TopicPartition(topic, 0));
            consumer.assign(partitions);
            consumer.seekToBeginning(partitions);
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                for (ConsumerRecord<String, byte[]> record : consumer.poll(Duration.ofMillis(200))) {
                    if (key.equals(record.key())) {
                        return record;
                    }
                }
            }
        }
        throw new AssertionError("Không có message key " + key + " trên " + topic + " sau " + timeout);
    }

    /** Đọc như consumer của service: writer schema lấy theo id trong message, reader schema là class sinh tự động. */
    public Object read(ConsumerRecord<String, byte[]> record) {
        return deserializer.deserialize(record.topic(), record.value());
    }

    /** Schema id trong wire format Confluent: byte 0, rồi 4 byte id. */
    public static int schemaId(ConsumerRecord<String, byte[]> record) {
        return ByteBuffer.wrap(record.value()).getInt(1);
    }
}
