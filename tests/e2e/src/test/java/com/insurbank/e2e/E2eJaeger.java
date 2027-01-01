package com.insurbank.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

/**
 * Jaeger thật, nhận vết từ các pod qua OTLP/HTTP (ADR-0025). Test đọc qua {@code /api/v3} ({@code /api/services} cũ không
 * còn trong Jaeger 2.23): dữ liệu trả về là OTLP, mọi vết khớp điều kiện nằm chung trong một {@code resourceSpans}.
 */
final class E2eJaeger implements AutoCloseable {

    /** Cùng phiên bản với {@code infra/docker/docker-compose.yml}. */
    private static final String IMAGE = "jaegertracing/jaeger:2.23.0";
    private static final int OTLP_HTTP = 4318;
    private static final int QUERY = 16686;
    private static final int MORE_THAN_ANY_TEST_MAKES = 5000;
    /** Chỉ service của mình: Jaeger tự ghi vết của chính nó dưới tên {@code jaeger}. */
    private static final List<String> SERVICES = List.of("policy-service", "payment-service");

    private final GenericContainer<?> container = new GenericContainer<>(IMAGE)
            .withExposedPorts(OTLP_HTTP, QUERY)
            .waitingFor(Wait.forHttp("/api/v3/services").forPort(QUERY).forStatusCode(200));
    private final HttpClient http = HttpClient.newHttpClient();
    private final ObjectMapper json = new ObjectMapper();

    /** Một span như Jaeger trả về. {@code parentId} là {@code null} với span gốc. */
    record JaegerSpan(
            String service, String name, String spanId, String parentId, Map<String, String> tags, Duration took) {}

    GenericContainer<?> container() {
        return container;
    }

    /** Giá trị cho {@code management.otlp.tracing.endpoint}. */
    String otlpEndpoint() {
        return "http://" + container.getHost() + ":" + container.getMappedPort(OTLP_HTTP) + "/v1/traces";
    }

    /** Rỗng nếu chưa có vết này. */
    List<JaegerSpan> trace(String traceId) {
        List<JaegerSpan> spans = new ArrayList<>();
        eachSpan(get("/api/v3/traces/" + traceId), (service, span) -> {
            Map<String, String> tags = new HashMap<>();
            span.path("attributes").forEach(tag ->
                    tags.put(tag.path("key").asText(), tag.path("value").path("stringValue").asText()));
            spans.add(new JaegerSpan(
                    service,
                    span.path("name").asText(),
                    span.path("spanId").asText(),
                    span.path("parentSpanId").textValue(),
                    tags,
                    Duration.ofNanos(span.path("endTimeUnixNano").asLong() - span.path("startTimeUnixNano").asLong())));
        });
        return spans;
    }

    /** Mã của mọi vết có một span của {@code service} mang thẻ này. */
    Set<String> traceIdsWithTag(String service, String key, String value) {
        return traceIds(search(service, Map.of(key, value)));
    }

    /** Số vết có span của một trong các service. */
    int traceCount() {
        Set<String> ids = new HashSet<>();
        SERVICES.forEach(service -> ids.addAll(traceIds(search(service, Map.of()))));
        return ids.size();
    }

    /** Toàn bộ nội dung Jaeger đang giữ: để chứng minh một giá trị KHÔNG có trong đó. */
    String everything() {
        return SERVICES.stream().map(service -> search(service, Map.of()).toString()).collect(Collectors.joining());
    }

    @Override
    public void close() {
        container.stop();
    }

    /** Khoảng thời gian là bắt buộc ở API này: lấy rộng hơn mọi lần chạy test. */
    private JsonNode search(String service, Map<String, String> tags) {
        Instant now = Instant.now();
        String query = "query.service_name=" + service
                + "&query.start_time_min=" + now.minus(Duration.ofHours(6))
                + "&query.start_time_max=" + now.plus(Duration.ofHours(1))
                + "&query.num_traces=" + MORE_THAN_ANY_TEST_MAKES;
        if (!tags.isEmpty()) {
            query += "&query.attributes="
                    + URLEncoder.encode(json.valueToTree(tags).toString(), StandardCharsets.UTF_8);
        }
        return get("/api/v3/traces?" + query);
    }

    private static Set<String> traceIds(JsonNode response) {
        Set<String> ids = new HashSet<>();
        eachSpan(response, (service, span) -> ids.add(span.path("traceId").asText()));
        return ids;
    }

    private static void eachSpan(JsonNode response, BiConsumer<String, JsonNode> consumer) {
        for (JsonNode resource : response.path("result").path("resourceSpans")) {
            String service = "";
            for (JsonNode attribute : resource.path("resource").path("attributes")) {
                if (attribute.path("key").asText().equals("service.name")) {
                    service = attribute.path("value").path("stringValue").asText();
                }
            }
            for (JsonNode scope : resource.path("scopeSpans")) {
                for (JsonNode span : scope.path("spans")) {
                    consumer.accept(service, span);
                }
            }
        }
    }

    private JsonNode get(String path) {
        URI uri = URI.create("http://" + container.getHost() + ":" + container.getMappedPort(QUERY) + path);
        try {
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 404) {
                return json.createObjectNode(); // không vết nào khớp
            }
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Jaeger trả " + response.statusCode() + ": " + response.body());
            }
            return json.readTree(response.body());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
