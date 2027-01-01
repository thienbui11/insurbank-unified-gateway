package com.insurbank.e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ListOffsetsResult.ListOffsetsResultInfo;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.common.TopicPartition;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;

/**
 * Hạ tầng thật cho test end-to-end và các tiến trình service chạy trên đó.
 *
 * <ul>
 *   <li>PostgreSQL riêng cho Policy và Payment (Database-per-Service, ADR-0003), Redis cho khóa của Payment.
 *   <li>Kafka KRaft và Confluent Schema Registry thật. Schema được đăng ký từ {@code contracts/events/*.avsc} trước khi
 *       service chạy, và producer chạy với {@code auto.register.schemas=false} như production: nếu code của service
 *       lệch hợp đồng thì test hỏng ở đây.
 *   <li>Mỗi service {@code e2e.instances} tiến trình (mặc định 2), profile {@code local} (ngân hàng giả lập V5, V9).
 *   <li>Nhà phát hành token {@link E2eIssuer} thay Keycloak: service nhận {@code issuer-uri} qua tham số dòng lệnh và
 *       kiểm JWT thật khi test gọi API. Policy xin token client credentials ở endpoint token của nó để gọi AI và
 *       Payment, như với Keycloak.
 *   <li>AI Service giả {@link E2eAiStub} (OCR + thẩm định ca vàng H1, H5): AI thật cần Ollama/Gemini và chạy hàng chục
 *       phút trên CPU, còn e2e chỉ cần chứng minh phần Java quanh nó.
 *   <li>{@link E2eJaeger} nhận vết của mọi pod (ADR-0025).
 * </ul>
 */
final class E2eEnvironment implements AutoCloseable {

    static final String PREMIUM_DUE = "insurbank.policy.premium-due.v1";
    static final String PAYMENT_SUCCEEDED = "insurbank.payment.succeeded.v1";
    static final String PAYMENT_FAILED = "insurbank.payment.failed.v1";
    static final String CLAIM_APPROVED = "insurbank.claim.approved.v1";

    /** Topic → file hợp đồng Avro của value. Subject theo TopicNameStrategy mặc định: {@code <topic>-value}. */
    private static final Map<String, String> CONTRACTS = Map.of(
            PREMIUM_DUE, "PremiumDue.avsc",
            PAYMENT_SUCCEEDED, "PaymentSucceeded.avsc",
            PAYMENT_FAILED, "PaymentFailed.avsc",
            CLAIM_APPROVED, "ClaimApproved.avsc");

    private static final int PARTITIONS = 3; // = listener.concurrency của hai service
    private static final String REDIS_PASSWORD = "e2e-redis";
    private static final Duration STARTUP_TIMEOUT = Duration.ofMinutes(3);
    /** Client dịch vụ của Policy (registration {@code policy-service}) và scope Payment đòi cho đặc trưng hành vi. */
    static final String POLICY_CLIENT = "policy-service";
    private static final String BEHAVIOR_SCOPE = "accounts:behavior:read";

    private final Path repoRoot = Path.of(System.getProperty("e2e.repo.root", "../.."));
    private final Path logDir = Path.of(System.getProperty("e2e.log.dir", "target/e2e-logs"));
    private final int instances = Integer.getInteger("e2e.instances", 2);

    private final Network network = Network.newNetwork();
    private final PostgreSQLContainer<?> policyDb = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("policy_db")
            .withUsername("policy_app")
            .withPassword("e2e-policy");
    private final PostgreSQLContainer<?> paymentDb = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("payment_db")
            .withUsername("payment_app")
            .withPassword("e2e-payment");
    private final GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine")
            .withCommand("redis-server", "--requirepass", REDIS_PASSWORD)
            .withExposedPorts(6379);
    // Listener thứ hai "kafka:19092" cho Schema Registry trong mạng Docker; service và test dùng cổng map ra host
    private final KafkaContainer kafka = new KafkaContainer("apache/kafka-native:3.8.0")
            .withNetwork(network)
            .withNetworkAliases("kafka")
            .withListener("kafka:19092");
    private final GenericContainer<?> schemaRegistry = new GenericContainer<>("confluentinc/cp-schema-registry:7.9.1")
            .withNetwork(network)
            .withNetworkAliases("schema-registry")
            .withEnv("SCHEMA_REGISTRY_HOST_NAME", "schema-registry")
            .withEnv("SCHEMA_REGISTRY_LISTENERS", "http://0.0.0.0:8081")
            .withEnv("SCHEMA_REGISTRY_KAFKASTORE_BOOTSTRAP_SERVERS", "PLAINTEXT://kafka:19092")
            .withEnv("SCHEMA_REGISTRY_SCHEMA_COMPATIBILITY_LEVEL", "full") // ADR-0019
            .withExposedPorts(8081)
            .dependsOn(kafka)
            .waitingFor(Wait.forHttp("/subjects").forStatusCode(200).withStartupTimeout(Duration.ofMinutes(2)));

    private final E2eJaeger jaeger = new E2eJaeger();

    private final List<ServiceProcess> services = new ArrayList<>();
    /** Sinh mỗi lượt chạy: không có secret cố định nào trong repo, kể cả của test. */
    private final String policyClientSecret = "e2e-" + UUID.randomUUID();
    private E2eIssuer issuer;
    private E2eAiStub aiStub;
    private JdbcTemplate policyJdbc;
    private JdbcTemplate paymentJdbc;

    /**
     * Khởi động hạ tầng, đăng ký hợp đồng, rồi các pod.
     *
     * @param lostResponseAccountRef tài khoản mà ngân hàng giả lập trừ tiền xong thì "mất phản hồi"
     */
    void start(String lostResponseAccountRef) throws Exception {
        Startables.deepStart(policyDb, paymentDb, redis, kafka, schemaRegistry, jaeger.container()).get(5, TimeUnit.MINUTES);
        issuer = E2eIssuer.start();
        issuer.registerClient(POLICY_CLIENT, policyClientSecret, BEHAVIOR_SCOPE);
        aiStub = E2eAiStub.start(issuer);
        createTopics();
        registerContracts();
        policyJdbc = jdbc(policyDb);
        paymentJdbc = jdbc(paymentDb);

        // Pod đầu tiên của mỗi service chạy Flyway một mình, như rolling deploy. Hai pod Payment cùng migrate thì
        // CREATE INDEX CONCURRENTLY (V6) của pod này chờ snapshot của pod kia, pod kia lại chờ advisory lock của
        // Flyway: PostgreSQL phải hủy một bên vì deadlock
        startPods(1, lostResponseAccountRef);
        for (int i = 2; i <= instances; i++) {
            startPods(i, lostResponseAccountRef);
        }
    }

    JdbcTemplate policyDb() {
        return policyJdbc;
    }

    JdbcTemplate paymentDb() {
        return paymentJdbc;
    }

    List<ServiceProcess> services() {
        return List.copyOf(services);
    }

    /** Địa chỉ của mọi pod Policy: test gửi request xen kẽ để chứng minh khóa nằm ở DB, không ở bộ nhớ một pod. */
    List<URI> policyUrls() {
        return podUrls("policy-");
    }

    /** Địa chỉ của mọi pod Payment, cùng mục đích với {@link #policyUrls()}. */
    List<URI> paymentUrls() {
        return podUrls("payment-");
    }

    private List<URI> podUrls(String prefix) {
        return services.stream()
                .filter(s -> s.name().startsWith(prefix))
                .map(ServiceProcess::baseUrl)
                .toList();
    }

    /** Access token ký bởi {@link E2eIssuer}, được mọi service tin. */
    String serviceToken(String clientId, String... scopes) {
        return issuer.serviceToken(clientId, scopes);
    }

    /** Access token của người dùng đăng nhập qua web (token Gateway chuyển tiếp tới Policy). */
    String userToken(String clientId, String subject, String... scopes) {
        return issuer.userToken(clientId, subject, scopes);
    }

    E2eAiStub aiStub() {
        return aiStub;
    }

    E2eJaeger jaeger() {
        return jaeger;
    }

    /** Tổng số message đã vào các topic {@code .DLT}: luồng chạy đúng thì phải bằng 0. */
    long deadLetterCount() throws Exception {
        try (Admin admin = admin()) {
            Map<TopicPartition, OffsetSpec> latest = CONTRACTS.keySet().stream()
                    .flatMap(topic -> IntStream.range(0, PARTITIONS)
                            .mapToObj(p -> new TopicPartition(topic + ".DLT", p)))
                    .collect(Collectors.toMap(tp -> tp, tp -> OffsetSpec.latest()));
            return admin.listOffsets(latest).all().get(30, TimeUnit.SECONDS).values().stream()
                    .mapToLong(ListOffsetsResultInfo::offset)
                    .sum();
        }
    }

    @Override
    public void close() {
        services.forEach(ServiceProcess::close);
        if (aiStub != null) {
            aiStub.close();
        }
        if (issuer != null) {
            issuer.close();
        }
        jaeger.close();
        Stream.of(schemaRegistry, kafka, redis, paymentDb, policyDb).forEach(GenericContainer::stop);
        network.close();
    }

    private void startPods(int index, String lostResponseAccountRef) throws Exception {
        // Payment trước để biết cổng: pod Policy thứ i hỏi đặc trưng hành vi ở pod Payment thứ i (production: qua Service)
        ServiceProcess payment = ServiceProcess.start(
                "payment-" + index, jar("e2e.payment.jar", "payment-service"),
                paymentArgs(lostResponseAccountRef), logDir);
        services.add(payment);
        ServiceProcess policy = ServiceProcess.start(
                "policy-" + index, jar("e2e.policy.jar", "policy-service"), policyArgs(payment.baseUrl()), logDir);
        services.add(policy);
        CompletableFuture<Void> policyReady = CompletableFuture.runAsync(() -> policy.awaitReady(STARTUP_TIMEOUT));
        CompletableFuture<Void> paymentReady = CompletableFuture.runAsync(() -> payment.awaitReady(STARTUP_TIMEOUT));
        try {
            CompletableFuture.allOf(policyReady, paymentReady).get(STARTUP_TIMEOUT.toSeconds() + 30, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause().getMessage(), e.getCause());
        }
    }

    private List<String> policyArgs(URI paymentUrl) {
        List<String> args = commonArgs(policyDb);
        args.addAll(List.of(
                // Job quét mỗi giây và thu lại sau 5 giây thay vì 1 phút và 1 ngày: test chạy trong vài chục giây
                "--insurbank.due-premium-job.initial-delay-ms=1000",
                "--insurbank.due-premium-job.interval-ms=1000",
                "--insurbank.premium-collection.retry-interval=5s",
                "--insurbank.lapse-job.enabled=false",
                // Hồ sơ nộp qua web: AI giả, Payment thật, token client credentials từ E2eIssuer
                "--insurbank.ai.base-url=" + aiStub.baseUrl(),
                "--insurbank.payment.base-url=" + paymentUrl,
                "--spring.security.oauth2.client.provider.insurbank.token-uri=" + issuer.tokenUri(),
                "--spring.security.oauth2.client.registration.policy-service.client-id=" + POLICY_CLIENT,
                "--spring.security.oauth2.client.registration.policy-service.client-secret=" + policyClientSecret,
                "--insurbank.claim-submission.initial-delay-ms=1000"));
        return args;
    }

    private List<String> paymentArgs(String lostResponseAccountRef) {
        List<String> args = commonArgs(paymentDb);
        args.addAll(List.of(
                "--spring.data.redis.host=" + redis.getHost(),
                "--spring.data.redis.port=" + redis.getMappedPort(6379),
                "--spring.data.redis.password=" + REDIS_PASSWORD,
                // Đối soát mỗi giây, payment đứng yên 3 giây đã là "treo" (production: 1 phút, 2 phút)
                "--insurbank.reconciliation.initial-delay-ms=1000",
                "--insurbank.reconciliation.interval-ms=1000",
                "--insurbank.reconciliation.min-age=3s",
                "--insurbank.housekeeping.enabled=false",
                "--insurbank.mock-bank.lost-response-account-refs=" + lostResponseAccountRef));
        return args;
    }

    private List<String> commonArgs(PostgreSQLContainer<?> db) {
        return new ArrayList<>(List.of(
                "--spring.profiles.active=local",
                "--spring.datasource.url=" + db.getJdbcUrl(),
                "--spring.datasource.username=" + db.getUsername(),
                "--spring.datasource.password=" + db.getPassword(),
                "--spring.kafka.bootstrap-servers=" + kafka.getBootstrapServers(),
                "--spring.kafka.properties.schema.registry.url=" + schemaRegistryUrl(),
                // Như production: schema đã đăng ký từ contracts/, producer không tự đăng ký (profile local thì có)
                "--spring.kafka.producer.properties.auto.register.schemas=false",
                "--spring.security.oauth2.resourceserver.jwt.issuer-uri=" + issuer.issuerUri(),
                "--management.otlp.tracing.endpoint=" + jaeger.otlpEndpoint(),
                "--insurbank.outbox.relay.initial-delay-ms=1000",
                "--insurbank.outbox.relay.poll-interval-ms=200",
                "--logging.level.com.insurbank=INFO"));
    }

    private Path jar(String property, String service) {
        String configured = System.getProperty(property);
        return configured != null
                ? Path.of(configured)
                : repoRoot.resolve("services/" + service + "/target/" + service + "-0.1.0-SNAPSHOT.jar");
    }

    private void createTopics() throws Exception {
        List<NewTopic> topics = CONTRACTS.keySet().stream()
                .flatMap(topic -> Stream.of(topic, topic + ".DLT"))
                .map(topic -> new NewTopic(topic, PARTITIONS, (short) 1))
                .toList();
        try (Admin admin = admin()) {
            admin.createTopics(topics).all().get(30, TimeUnit.SECONDS);
        }
    }

    /**
     * Đăng ký đúng file hợp đồng trong {@code contracts/events}, như bước đăng ký schema của CI. Topic {@code .DLT}
     * cũng cần subject: consumer ghi lại bản ghi Avro đã đọc được bằng {@code KafkaAvroSerializer}, và với
     * {@code auto.register.schemas=false} thiếu subject thì không ghi được vào DLT.
     */
    private void registerContracts() throws IOException, InterruptedException {
        ObjectMapper json = new ObjectMapper();
        HttpClient http = HttpClient.newHttpClient();
        for (Map.Entry<String, String> contract : CONTRACTS.entrySet()) {
            String schema = Files.readString(repoRoot.resolve("contracts/events").resolve(contract.getValue()));
            String body = json.writeValueAsString(Map.of("schema", schema));
            for (String topic : List.of(contract.getKey(), contract.getKey() + ".DLT")) {
                HttpRequest request = HttpRequest.newBuilder(
                                URI.create(schemaRegistryUrl() + "/subjects/" + topic + "-value/versions"))
                        .header("Content-Type", "application/vnd.schemaregistry.v1+json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() != 200) {
                    throw new IllegalStateException("Đăng ký " + contract.getValue() + " cho " + topic
                            + " thất bại: " + response.statusCode() + " " + response.body());
                }
            }
        }
    }

    private String schemaRegistryUrl() {
        return "http://" + schemaRegistry.getHost() + ":" + schemaRegistry.getMappedPort(8081);
    }

    private Admin admin() {
        return Admin.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers()));
    }

    private static JdbcTemplate jdbc(PostgreSQLContainer<?> db) {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setURL(db.getJdbcUrl());
        dataSource.setUser(db.getUsername());
        dataSource.setPassword(db.getPassword());
        return new JdbcTemplate(dataSource);
    }
}
