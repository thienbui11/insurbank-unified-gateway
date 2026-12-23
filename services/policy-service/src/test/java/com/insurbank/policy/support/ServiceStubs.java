package com.insurbank.policy.support;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * AI Service, Payment Service và endpoint token giả cho IT, trên một {@link HttpServer} của JDK (không thêm thư viện).
 *
 * <p>Giữ đúng những điểm hợp đồng mà client Java dễ làm sai: AI trả 411 khi upload không có {@code Content-Length},
 * 401 khi thiếu Bearer token, {@code POST /v1/claims/assess} trả lại đúng bản đã lưu khi gửi lại cùng
 * {@code Idempotency-Key}. Mọi request được ghi lại để test kiểm header và body.
 */
public final class ServiceStubs {

    public static final String TOKEN = "stub-service-token";

    public record Reply(int status, Map<String, String> headers, String body) {
        public static Reply json(int status, String body) {
            return new Reply(status, Map.of("Content-Type", "application/json"), body);
        }

        public static Reply problem(int status, String code) {
            return new Reply(status, Map.of("Content-Type", "application/problem+json"),
                    "{\"type\":\"https://insurbank.dev/problems/" + code + "\",\"title\":\"x\",\"status\":" + status
                            + ",\"code\":\"" + code + "\"}");
        }

        public Reply withHeader(String name, String value) {
            Map<String, String> copy = new java.util.HashMap<>(headers);
            copy.put(name, value);
            return new Reply(status, copy, body);
        }
    }

    public record Recorded(String method, String path, Map<String, List<String>> headers, byte[] body) {
        public String header(String name) {
            return headers.entrySet().stream()
                    .filter(e -> e.getKey().equalsIgnoreCase(name))
                    .map(e -> e.getValue().get(0))
                    .findFirst()
                    .orElse(null);
        }

        public String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpServer server;
    public final List<Recorded> requests = new CopyOnWriteArrayList<>();
    public final AtomicInteger tokenCalls = new AtomicInteger();

    // ------------------------------------------------------------------ hành vi chỉnh được từ test
    public volatile Function<UUID, Reply> ocrJob;
    public volatile Reply ocrSubmitFailure;
    /** Trả lời lần lượt trước khi dùng {@link #assessDefault}; chỉ 201 được lưu để trả lại theo khóa. */
    public final ConcurrentLinkedDeque<Reply> assessScript = new ConcurrentLinkedDeque<>();
    public volatile Function<JsonNode, Reply> assessDefault;
    public volatile Runnable duringAssess = () -> {};
    public volatile Duration assessDelay = Duration.ZERO;
    public volatile Function<String, Reply> behavior;
    private final Map<String, Reply> storedAssessments = new ConcurrentHashMap<>();

    public ServiceStubs() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", this::handle);
        server.start();
        reset();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    public void reset() {
        requests.clear();
        tokenCalls.set(0);
        ocrSubmitFailure = null;
        ocrJob = jobId -> Reply.json(200, ocrJobJson(jobId, "SUCCEEDED", null));
        assessScript.clear();
        assessDefault = request -> Reply.json(201, assessment(request, "APPROVE", "21838000.00", "21838000.00",
                "21838000.00", 0));
        duringAssess = () -> {};
        assessDelay = Duration.ZERO;
        behavior = accountRef -> Reply.json(200,
                "{\"asOf\":\"2026-11-02\",\"accountAgeDays\":400,\"salaryCredits3m\":3,"
                        + "\"thirdPartyCreditBeforePremium\":false}");
        storedAssessments.clear();
    }

    public List<Recorded> requests(String method, String pathPrefix) {
        return requests.stream().filter(r -> r.method().equals(method) && r.path().startsWith(pathPrefix)).toList();
    }

    // ------------------------------------------------------------------ dữ liệu mẫu

    public static final String TAX_CODE = "0319000233";
    public static final String SYMBOL = "1C26TSM";

    /** Số hóa đơn 8 chữ số suy ra từ job: mặc định mỗi hồ sơ một hóa đơn, các test không đụng nhau. */
    public static String invoiceNo(UUID jobId) {
        return "%08d".formatted(1 + Math.floorMod(jobId.getLeastSignificantBits(), 99_999_998L));
    }

    public static String ocrJobJson(UUID jobId, String status, String purgedAt) {
        return ocrJobJson(jobId, status, purgedAt, invoiceNo(jobId), "VERIFIED");
    }

    /**
     * Job OCR đúng hợp đồng {@code OcrJob} của AI Service.
     *
     * @param invoiceNo {@code null} = AI không đọc được số hóa đơn (JSON {@code null})
     * @param verification kết quả tra cứu hóa đơn điện tử
     */
    public static String ocrJobJson(
            UUID jobId, String status, String purgedAt, String invoiceNo, String verification) {
        ObjectNode job = JSON.createObjectNode();
        job.put("jobId", jobId.toString());
        job.put("status", status);
        job.put("createdAt", "2026-11-02T01:00:00Z");
        job.putNull("completedAt");
        job.put("failureReason", status.equals("FAILED") ? "EXTRACTION_UNPARSEABLE" : null);
        job.put("purgedAt", purgedAt);
        if (purgedAt != null || !status.equals("SUCCEEDED")) {
            job.putNull("result");
        } else {
            ObjectNode result = job.putObject("result");
            ObjectNode extraction = result.putObject("extraction");
            extraction.put("invoice_type", "HOSPITAL");
            extraction.put("seller_tax_code", TAX_CODE);
            extraction.put("invoice_symbol", SYMBOL);
            extraction.put("invoice_no", invoiceNo);
            result.putArray("findings");
            ObjectNode lookup = result.putObject("verification");
            lookup.put("status", verification);
            lookup.putArray("mismatched_fields");
            result.put("review_required", !verification.equals("VERIFIED"));
        }
        job.putNull("extractor");
        return job.toString();
    }

    /** Báo cáo thẩm định đúng hợp đồng {@code ClaimAssessment}; số tiền {@code null} truyền chuỗi null Java. */
    public static String assessment(
            JsonNode request, String decision, String claimed, String covered, String approved, Integer fraudScore) {
        ObjectNode a = JSON.createObjectNode();
        a.put("assessmentId", UUID.randomUUID().toString());
        a.put("claimId", request.path("claimId").asText());
        a.put("ocrJobId", request.path("ocrJobId").asText());
        a.put("productVersion", request.path("productVersion").asText());
        a.put("createdAt", "2026-11-02T01:00:05Z");
        a.put("decision", decision);
        a.put("claimedAmount", claimed);
        a.put("coveredAmount", covered);
        a.put("approvedAmount", approved);
        a.put("currency", "VND");
        a.put("claimKind", "INPATIENT");
        if (fraudScore == null) {
            a.putNull("fraud");
        } else {
            ObjectNode fraud = a.putObject("fraud");
            fraud.put("score", fraudScore);
            fraud.put("routing", fraudScore < 30 ? "AUTO" : fraudScore < 60 ? "MANUAL_REVIEW" : "SIU_REFERRAL");
            fraud.putArray("signals");
        }
        a.putArray("reasons");
        a.putArray("citedClauses").add("SK-4.1");
        a.putArray("lines");
        a.putArray("adjustments");
        a.putNull("customerAction");
        a.put("customerMessage", "Thư mẫu");
        ObjectNode audit = a.putObject("audit");
        audit.put("status", "ACCEPTED");
        audit.putArray("contextClauses");
        audit.putNull("model");
        audit.putNull("promptVersion");
        audit.putNull("problem");
        audit.putNull("narrativeReason");
        return a.toString();
    }

    // ------------------------------------------------------------------ xử lý request

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        byte[] body = exchange.getRequestBody().readAllBytes();
        requests.add(new Recorded(method, exchange.getRequestURI().toString(),
                Map.copyOf(exchange.getRequestHeaders()), body));
        Reply reply;
        try {
            reply = route(exchange, method, path, body);
        } catch (RuntimeException e) {
            reply = Reply.json(500, "{\"error\":\"" + e.getClass().getSimpleName() + "\"}");
        }
        send(exchange, reply);
    }

    private Reply route(HttpExchange exchange, String method, String path, byte[] body) {
        if (method.equals("POST") && path.equals("/token")) {
            tokenCalls.incrementAndGet();
            return Reply.json(200, "{\"access_token\":\"" + TOKEN + "\",\"token_type\":\"Bearer\",\"expires_in\":300}");
        }
        if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
            return Reply.problem(401, "unauthorized");
        }
        if (method.equals("POST") && path.equals("/v1/ocr/invoices")) {
            if (exchange.getRequestHeaders().getFirst("Content-Length") == null) {
                return Reply.problem(411, "ocr-length-required");
            }
            if (ocrSubmitFailure != null) {
                return ocrSubmitFailure;
            }
            return Reply.json(202, "{\"jobId\":\"" + UUID.randomUUID() + "\",\"status\":\"PENDING\"}");
        }
        if (method.equals("GET") && path.startsWith("/v1/ocr/jobs/")) {
            return ocrJob.apply(UUID.fromString(path.substring("/v1/ocr/jobs/".length())));
        }
        if (method.equals("POST") && path.equals("/v1/claims/assess")) {
            return assess(exchange.getRequestHeaders().getFirst("Idempotency-Key"), body);
        }
        if (method.equals("GET") && path.startsWith("/v1/accounts/") && path.endsWith("/behavior-features")) {
            String accountRef = path.substring("/v1/accounts/".length(), path.length() - "/behavior-features".length());
            return behavior.apply(accountRef);
        }
        return Reply.problem(404, "not-found");
    }

    private Reply assess(String key, byte[] body) {
        Reply stored = storedAssessments.get(key);
        if (stored != null) {
            return stored.withHeader("Idempotent-Replayed", "true");
        }
        duringAssess.run();
        try {
            Thread.sleep(assessDelay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Reply reply = assessScript.pollFirst();
        if (reply == null) {
            try {
                reply = assessDefault.apply(JSON.readTree(body));
            } catch (IOException e) {
                return Reply.problem(422, "invalid-request");
            }
        }
        if (reply.status() == 201) {
            Reply previous = storedAssessments.putIfAbsent(key, reply);
            return previous != null ? previous : reply;
        }
        return reply;
    }

    private static void send(HttpExchange exchange, Reply reply) throws IOException {
        reply.headers().forEach((name, value) -> exchange.getResponseHeaders().set(name, value));
        byte[] bytes = reply.body() == null ? new byte[0] : reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(reply.status(), bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
