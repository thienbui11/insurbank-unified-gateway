package com.insurbank.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI Intelligent Service giả cho e2e hồ sơ bồi thường (thiết kế Tuần 10, mục 3.5). Trả đúng hình dạng hợp đồng
 * {@code contracts/openapi/ai-service.yaml} cho ba endpoint Policy gọi, với báo cáo thẩm định của ca vàng H1 và H5, và
 * của H1 nộp trùng hóa đơn.
 *
 * <p>Không OCR, không LLM: stub đọc nhãn PNG {@code doc_id} mà bộ sinh dữ liệu ghi lên ảnh vàng ({@code golden-H1},
 * {@code golden-H5}) để chọn báo cáo, và nhãn {@code invoice_no} của test làm số hóa đơn "đọc được", nên kết quả cố định và test chạy trong vài giây thay vì 10-25 phút trên CPU. Thứ được kiểm là những gì
 * Policy gửi đi, như AI thật kiểm:
 *
 * <ul>
 *   <li>Bearer token ký bởi {@link E2eIssuer}; chủ sở hữu job = {@code azp}, job của chủ khác trả 404.
 *   <li>Upload multipart phải có {@code Content-Length} (411), ảnh PNG/JPEG; cùng ảnh cùng chủ thì trả lại job cũ
 *       (AI chống trùng theo SHA-256 ảnh).
 *   <li>{@code POST /v1/claims/assess}: body không có trường lạ, tiền là chuỗi, thời điểm có múi giờ; cùng
 *       {@code Idempotency-Key} cùng body trả bản đã lưu kèm {@code Idempotent-Replayed: true}, khác body thì 422.
 * </ul>
 *
 * <p>Mọi upload và lời gọi thẩm định được ghi lại để test kiểm header và body (đặc trưng hành vi, correlation id).
 */
final class E2eAiStub implements AutoCloseable {

    static final String RULES_VERSION = "SK-2026.1";
    static final String SELLER_TAX_CODE = "0319000233";
    static final String INVOICE_SYMBOL = "1C26TSM";
    /** Job OCR "chạy" chừng này rồi mới xong: Policy đi qua nhánh {@code OCR_PENDING} như với AI thật. */
    private static final Duration OCR_DURATION = Duration.ofSeconds(1);
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("^[\\x21-\\x7E]{8,128}$");
    private static final Pattern BOUNDARY = Pattern.compile("boundary=\"?([^\";]+)\"?");
    private static final Pattern PART_NAME = Pattern.compile("name=\"([^\"]+)\"");
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
    private static final byte[] JPEG = {(byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final Set<String> REQUEST_FIELDS =
            Set.of("claimId", "productVersion", "ocrJobId", "policy", "incident", "history");
    private static final Set<String> POLICY_FIELDS = Set.of("effectiveAt", "plate", "insuredVehicle", "inpatientUsed");
    private static final Set<String> HISTORY_FIELDS = Set.of("duplicateOfClaimId", "imagePhashSimilarity", "behavior");
    private static final Set<String> BEHAVIOR_FIELDS =
            Set.of("accountAgeDays", "salaryCredits3m", "thirdPartyCreditBeforePremium");

    /** Một lần nộp ảnh lên {@code POST /v1/ocr/invoices} được chấp nhận. */
    record OcrUpload(String client, String invoiceType, String imageSha256, UUID jobId) {}

    /** Một lời gọi {@code POST /v1/claims/assess} (kể cả bị từ chối), với header Policy gửi kèm. */
    record AssessCall(
            String client, String idempotencyKey, String correlationId, JsonNode body, int status, boolean replayed) {}

    private record Job(
            UUID id, String owner, String docId, String invoiceNo, String invoiceType, Instant createdAt) {

        boolean known() {
            return "golden-H1".equals(docId) || "golden-H5".equals(docId);
        }

        String status(Instant now) {
            if (now.isBefore(createdAt.plus(OCR_DURATION))) {
                return "PROCESSING";
            }
            return known() ? "SUCCEEDED" : "FAILED";
        }
    }

    private record Stored(JsonNode request, String response) {}

    private record Reply(int status, Map<String, String> headers, String body) {}

    private final ObjectMapper json = new ObjectMapper();
    private final E2eIssuer issuer;
    private final HttpServer server;
    private final Map<UUID, Job> jobs = new ConcurrentHashMap<>();
    private final Map<String, UUID> jobsByImage = new ConcurrentHashMap<>();
    private final Map<String, Stored> assessments = new ConcurrentHashMap<>();
    private final List<OcrUpload> uploads = new CopyOnWriteArrayList<>();
    private final List<AssessCall> assessCalls = new CopyOnWriteArrayList<>();
    private final Set<String> callers = ConcurrentHashMap.newKeySet();

    private E2eAiStub(E2eIssuer issuer, HttpServer server) {
        this.issuer = issuer;
        this.server = server;
    }

    static E2eAiStub start(E2eIssuer issuer) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        E2eAiStub stub = new E2eAiStub(issuer, server);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/", stub::handle);
        server.start();
        return stub;
    }

    /** Giá trị cho {@code insurbank.ai.base-url} của Policy. */
    String baseUrl() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    List<OcrUpload> uploads() {
        return List.copyOf(uploads);
    }

    List<AssessCall> assessCalls(String claimId) {
        return assessCalls.stream().filter(c -> claimId.equals(c.body().path("claimId").asText(null))).toList();
    }

    /** {@code azp} của mọi token đã gọi stub: Policy phải dùng token của chính nó, không chuyển tiếp token người dùng. */
    Set<String> callers() {
        return Set.copyOf(callers);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // ------------------------------------------------------------------ định tuyến

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        byte[] body = exchange.getRequestBody().readAllBytes();
        Reply reply;
        try {
            Optional<String> client = authenticate(exchange);
            if (client.isEmpty()) {
                reply = problem(401, "unauthorized");
            } else if (method.equals("POST") && path.equals("/v1/ocr/invoices")) {
                reply = submitOcr(exchange, client.get(), body);
            } else if (method.equals("GET") && path.startsWith("/v1/ocr/jobs/")) {
                reply = ocrJob(client.get(), path.substring("/v1/ocr/jobs/".length()));
            } else if (method.equals("POST") && path.equals("/v1/claims/assess")) {
                reply = assess(exchange, client.get(), body);
            } else {
                reply = problem(404, "not-found");
            }
        } catch (RuntimeException e) {
            reply = new Reply(500, Map.of("Content-Type", "application/json"),
                    "{\"error\":\"" + e.getClass().getSimpleName() + "\"}");
        }
        send(exchange, reply);
    }

    private Optional<String> authenticate(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return Optional.empty();
        }
        Optional<String> client = issuer.verify(header.substring(7).strip())
                .map(claims -> claims.get("azp"))
                .filter(String.class::isInstance)
                .map(String.class::cast);
        client.ifPresent(callers::add);
        return client;
    }

    // ------------------------------------------------------------------ OCR

    private Reply submitOcr(HttpExchange exchange, String client, byte[] body) {
        if (exchange.getRequestHeaders().getFirst("Content-Length") == null) {
            return problem(411, "ocr-length-required");
        }
        Map<String, byte[]> parts = multipart(exchange.getRequestHeaders().getFirst("Content-Type"), body);
        byte[] image = parts.get("image");
        String invoiceType = parts.containsKey("invoiceType")
                ? new String(parts.get("invoiceType"), StandardCharsets.UTF_8)
                : null;
        if (image == null) {
            return problem(422, "invalid-request");
        }
        if (!"HOSPITAL".equals(invoiceType) && !"GARAGE".equals(invoiceType)) {
            return problem(422, "ocr-invalid-invoice-type");
        }
        if (!startsWith(image, PNG) && !startsWith(image, JPEG)) {
            return problem(415, "ocr-unsupported-media-type");
        }
        String sha256 = sha256(image);
        UUID jobId = jobsByImage.computeIfAbsent(client + "|" + sha256, k -> {
            Map<String, String> labels = pngText(image);
            Job job = new Job(UUID.randomUUID(), client, labels.get("doc_id"), labels.get("invoice_no"), invoiceType,
                    Instant.now());
            jobs.put(job.id(), job);
            return job.id();
        });
        uploads.add(new OcrUpload(client, invoiceType, sha256, jobId));
        return jsonReply(202, Map.of(), Map.of("jobId", jobId.toString(), "status", "PENDING"));
    }

    private Reply ocrJob(String client, String rawId) {
        Job job = findJob(client, rawId);
        if (job == null) {
            return problem(404, "ocr-job-not-found");
        }
        Instant now = Instant.now();
        String status = job.status(now);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jobId", job.id().toString());
        body.put("status", status);
        body.put("createdAt", job.createdAt().toString());
        body.put("completedAt", status.equals("PROCESSING") ? null : job.createdAt().plus(OCR_DURATION).toString());
        body.put("failureReason", status.equals("FAILED") ? "EXTRACTION_UNPARSEABLE" : null);
        body.put("purgedAt", null);
        body.put("result", status.equals("SUCCEEDED") ? ocrResult(job) : null);
        body.put("extractor", status.equals("PROCESSING") ? null : extractor());
        Map<String, String> headers = status.equals("PROCESSING") ? Map.of("Retry-After", "1") : Map.of();
        return jsonReply(200, headers, body);
    }

    /** {@code OcrResult}: hóa đơn đọc được đủ bộ ba định danh và tra cứu khớp. */
    private ObjectNode ocrResult(Job job) {
        ObjectNode result = json.createObjectNode();
        ObjectNode extraction = result.putObject("extraction");
        extraction.put("invoice_type", job.invoiceType());
        extraction.put("seller_tax_code", SELLER_TAX_CODE);
        extraction.put("invoice_symbol", INVOICE_SYMBOL);
        extraction.put("invoice_no", job.invoiceNo());
        result.putArray("findings");
        ObjectNode verification = result.putObject("verification");
        verification.put("status", "VERIFIED");
        verification.putArray("mismatched_fields");
        result.putObject("field_confidence");
        result.putNull("confidence_table");
        result.put("review_required", false);
        result.putArray("review_reasons");
        return result;
    }

    private static Map<String, Object> extractor() {
        Map<String, Object> extractor = new LinkedHashMap<>();
        extractor.put("provider", "e2e-stub");
        extractor.put("model", null);
        extractor.put("modelDigest", null);
        extractor.put("promptVersion", null);
        extractor.put("fallbackReason", null);
        return extractor;
    }

    private Job findJob(String client, String rawId) {
        try {
            Job job = jobs.get(UUID.fromString(rawId));
            // Job của chủ khác trả như không tồn tại: không lộ việc job có thật (chống IDOR, như AI thật)
            return job != null && job.owner().equals(client) ? job : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------ thẩm định

    private Reply assess(HttpExchange exchange, String client, byte[] raw) {
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        String correlationId = exchange.getRequestHeaders().getFirst("X-Correlation-Id");
        JsonNode body;
        try {
            body = json.readTree(raw);
        } catch (IOException e) {
            body = json.createObjectNode();
        }
        Reply reply = assess(client, key, body);
        assessCalls.add(new AssessCall(client, key, correlationId, body, reply.status(),
                "true".equals(reply.headers().get("Idempotent-Replayed"))));
        return reply;
    }

    private Reply assess(String client, String key, JsonNode body) {
        if (key == null || !IDEMPOTENCY_KEY.matcher(key).matches()) {
            return problem(400, "invalid-idempotency-key");
        }
        if (!validRequest(body)) {
            return problem(422, "invalid-request");
        }
        Stored stored = assessments.get(client + "|" + key);
        if (stored != null) {
            return stored.request().equals(body)
                    ? new Reply(201, Map.of("Content-Type", "application/json", "Idempotent-Replayed", "true"),
                            stored.response())
                    : problem(422, "idempotency-key-reused");
        }
        if (!RULES_VERSION.equals(body.path("productVersion").asText())) {
            return problem(422, "claim-unknown-product-version");
        }
        Job job = findJob(client, body.path("ocrJobId").asText());
        if (job == null) {
            return problem(422, "claim-ocr-job-not-found");
        }
        switch (job.status(Instant.now())) {
            case "PROCESSING" -> {
                Reply notReady = problem(409, "claim-ocr-job-not-ready");
                Map<String, String> headers = new HashMap<>(notReady.headers());
                headers.put("Retry-After", "1");
                return new Reply(409, headers, notReady.body());
            }
            case "FAILED" -> {
                return problem(422, "claim-ocr-job-failed");
            }
            default -> {
                // SUCCEEDED: thẩm định bên dưới
            }
        }
        String report = report(body, job).toString();
        Stored previous = assessments.putIfAbsent(client + "|" + key, new Stored(body, report));
        if (previous != null) {
            return assess(client, key, body); // request song song cùng khóa vừa lưu trước: trả theo bản đó
        }
        return new Reply(201, Map.of("Content-Type", "application/json", "Idempotent-Replayed", "false",
                "Location", "/v1/claims/assessments/" + UUID.randomUUID()), report);
    }

    /** {@code AssessClaimRequest}: trường bắt buộc, không trường lạ, tiền là chuỗi, thời điểm có múi giờ. */
    private static boolean validRequest(JsonNode body) {
        if (!body.isObject() || !onlyFields(body, REQUEST_FIELDS)) {
            return false;
        }
        JsonNode policy = body.path("policy");
        JsonNode history = body.path("history");
        JsonNode behavior = history.path("behavior");
        boolean required = body.path("claimId").isTextual() && body.path("productVersion").isTextual()
                && body.path("ocrJobId").isTextual() && policy.isObject() && onlyFields(policy, POLICY_FIELDS);
        JsonNode used = policy.path("inpatientUsed");
        boolean money = used.isMissingNode() || used.isNull()
                || (used.isTextual() && used.asText().matches("^\\d{1,17}(\\.\\d{1,2})?$"));
        boolean behaviorShape = behavior.isMissingNode() || behavior.isNull()
                || (behavior.isObject() && onlyFields(behavior, BEHAVIOR_FIELDS));
        JsonNode duplicateOf = history.path("duplicateOfClaimId");
        boolean duplicateShape = duplicateOf.isMissingNode() || duplicateOf.isNull() || duplicateOf.isTextual();
        boolean historyShape = history.isMissingNode()
                || (history.isObject() && onlyFields(history, HISTORY_FIELDS) && behaviorShape && duplicateShape);
        return required && money && historyShape && offsetDateTime(policy.path("effectiveAt").asText());
    }

    private static boolean onlyFields(JsonNode node, Set<String> allowed) {
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            if (!allowed.contains(names.next())) {
                return false;
            }
        }
        return true;
    }

    private static boolean offsetDateTime(String value) {
        try {
            OffsetDateTime.parse(value);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /**
     * Báo cáo của ca vàng ({@code mock-data/claims/golden_cases.json}). H1: hợp lệ, Fraud Score 0, được tự duyệt. H5:
     * {@code MANUAL_REVIEW}, Fraud Score 50, chưa có số đề xuất (giữ lại chờ xác minh), người duyệt phải nhập số.
     *
     * <p>Policy báo {@code history.duplicateOfClaimId}: một tín hiệu {@code DUP_INVOICE} 50 điểm theo SK-6.2, chờ người
     * duyệt. Số đề xuất vẫn có, như AI thật: chỉ tín hiệu về điều kiện bồi thường (VD {@code EARLY_CLAIM}) mới giữ số lại.
     */
    private ObjectNode report(JsonNode request, Job job) {
        boolean h1 = "golden-H1".equals(job.docId());
        String duplicateOf = request.at("/history/duplicateOfClaimId").asText("");
        boolean duplicate = !duplicateOf.isEmpty();
        boolean clean = h1 && !duplicate;
        ObjectNode a = json.createObjectNode();
        a.put("assessmentId", UUID.randomUUID().toString());
        a.put("claimId", request.path("claimId").asText());
        a.put("ocrJobId", job.id().toString());
        a.put("productVersion", RULES_VERSION);
        a.put("createdAt", Instant.now().toString());
        a.put("decision", clean ? "APPROVE" : "MANUAL_REVIEW");
        a.put("claimedAmount", h1 ? "21838000.00" : "55200000.00");
        a.put("coveredAmount", h1 ? "21838000.00" : "55200000.00");
        if (h1) {
            a.put("approvedAmount", "21838000.00");
        } else {
            a.putNull("approvedAmount");
        }
        a.put("currency", "VND");
        a.put("claimKind", "INPATIENT");
        ObjectNode fraud = a.putObject("fraud");
        ArrayNode signals = fraud.putArray("signals");
        if (duplicate) {
            signal(signals, "DUP_INVOICE", 50, "Hóa đơn đã dùng ở hồ sơ " + duplicateOf);
        } else if (!h1) {
            signal(signals, "EARLY_CLAIM", 15, "Sự kiện 34 ngày sau ngày hiệu lực");
            signal(signals, "NEAR_LIMIT", 10, "Số yêu cầu sát trần quyền lợi");
            signal(signals, "BEHAVIOR_ANOMALY", 20, "Tài khoản mới, không có lương, tiền cá nhân vào ngay trước kỳ phí");
            signal(signals, "LLM_NARRATIVE", 5, "Tường thuật chưa khớp hồ sơ bệnh án");
        }
        int score = 0;
        for (JsonNode s : signals) {
            score += s.path("weight").intValue();
        }
        fraud.put("score", score);
        fraud.put("routing", score < 30 ? "AUTO" : score < 60 ? "MANUAL_REVIEW" : "SIU_REFERRAL");
        ArrayNode reasons = a.putArray("reasons");
        ObjectNode reason = reasons.addObject();
        reason.put("code", clean ? "BENEFIT" : "FRAUD_MANUAL_REVIEW");
        reason.put("clauseId", clean ? "SK-4.1" : duplicate ? "SK-6.2" : "SK-3.1");
        reason.put("detail", clean ? "Chi phí nội trú thuộc phạm vi bảo hiểm" : "Fraud Score 30-59: chuyển người duyệt");
        ArrayNode clauses = a.putArray("citedClauses");
        (clean ? List.of("SK-4.1", "SK-4.2") : List.of(duplicate ? "SK-6.2" : "SK-3.1", "SK-4.2")).forEach(clauses::add);
        a.putArray("lines");
        a.putArray("adjustments");
        a.putNull("customerAction");
        a.put("customerMessage", clean ? "Thư chấp thuận (mẫu e2e)" : "Thư hồ sơ đang xem xét (mẫu e2e)");
        ObjectNode audit = a.putObject("audit");
        audit.put("status", "ACCEPTED");
        audit.set("contextClauses", clauses.deepCopy());
        audit.put("model", "e2e-stub");
        audit.putNull("promptVersion");
        audit.putNull("problem");
        audit.putNull("narrativeReason");
        return a;
    }

    private static void signal(ArrayNode signals, String code, int weight, String evidence) {
        ObjectNode signal = signals.addObject();
        signal.put("code", code);
        signal.put("weight", weight);
        signal.put("evidence", evidence);
    }

    // ------------------------------------------------------------------ hỗ trợ

    /**
     * Tách multipart theo boundary. Làm việc trên ISO-8859-1 để byte ảnh đi qua nguyên vẹn (mỗi byte một ký tự).
     */
    private static Map<String, byte[]> multipart(String contentType, byte[] body) {
        Map<String, byte[]> parts = new HashMap<>();
        if (contentType == null || !contentType.startsWith("multipart/form-data")) {
            return parts;
        }
        Matcher boundary = BOUNDARY.matcher(contentType);
        if (!boundary.find()) {
            return parts;
        }
        String text = new String(body, StandardCharsets.ISO_8859_1);
        for (String part : text.split(Pattern.quote("--" + boundary.group(1)))) {
            int headerEnd = part.indexOf("\r\n\r\n");
            Matcher name = PART_NAME.matcher(headerEnd < 0 ? "" : part.substring(0, headerEnd));
            if (!name.find()) {
                continue; // phần mở đầu, hoặc "--\r\n" sau boundary cuối
            }
            String content = part.substring(headerEnd + 4);
            if (content.endsWith("\r\n")) {
                content = content.substring(0, content.length() - 2);
            }
            parts.put(name.group(1), content.getBytes(StandardCharsets.ISO_8859_1));
        }
        return parts;
    }

    /** Các chunk {@code tEXt} của ảnh PNG (nhãn {@code data_class}, {@code doc_id} của bộ sinh dữ liệu). */
    private static Map<String, String> pngText(byte[] png) {
        Map<String, String> text = new HashMap<>();
        int i = PNG.length;
        while (startsWith(png, PNG) && i + 12 <= png.length) {
            int length = ByteBuffer.wrap(png, i, 4).getInt();
            if (length < 0 || i + 12L + length > png.length) {
                break;
            }
            String type = new String(png, i + 4, 4, StandardCharsets.ISO_8859_1);
            if (type.equals("tEXt")) {
                String chunk = new String(png, i + 8, length, StandardCharsets.ISO_8859_1);
                int nul = chunk.indexOf('\0');
                if (nul > 0) {
                    text.put(chunk.substring(0, nul), chunk.substring(nul + 1));
                }
            } else if (type.equals("IEND")) {
                break;
            }
            i += 12 + length;
        }
        return text;
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean startsWith(byte[] bytes, byte[] prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (bytes[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private Reply jsonReply(int status, Map<String, String> headers, Object body) {
        Map<String, String> all = new HashMap<>(headers);
        all.put("Content-Type", "application/json");
        try {
            return new Reply(status, all, json.writeValueAsString(body));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Reply problem(int status, String code) {
        return new Reply(status, Map.of("Content-Type", "application/problem+json"),
                "{\"type\":\"https://insurbank.dev/problems/" + code + "\",\"title\":\"" + code + "\",\"status\":"
                        + status + ",\"code\":\"" + code + "\"}");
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
