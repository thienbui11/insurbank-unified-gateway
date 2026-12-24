package com.insurbank.policy.adapter.out.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.insurbank.policy.application.port.out.BehaviorFeaturesPort.BehaviorFeatures;
import com.insurbank.policy.application.port.out.ClaimAssessmentPort;
import com.insurbank.policy.application.port.out.ExternalServiceUnavailableException;
import com.insurbank.policy.application.port.out.InvoiceOcrPort;
import com.insurbank.policy.domain.model.InvoiceIdentity;
import com.insurbank.policy.domain.model.InvoiceType;
import com.insurbank.policy.domain.model.Money;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.util.StreamUtils;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Client của AI Intelligent Service (hợp đồng {@code contracts/openapi/ai-service.yaml}).
 *
 * <ul>
 *   <li>Hai {@code RestClient}: {@code fast} cho OCR (timeout ngắn), {@code slow} cho {@code POST /v1/claims/assess}
 *       (AI giới hạn bước LLM ở 90 s nên bên gọi chờ lâu hơn trần đó).</li>
 *   <li>Hai circuit breaker theo cùng ranh giới. Ở trạng thái nửa mở breaker chỉ cho vài lời gọi thử; dùng chung thì một
 *       cuộc thẩm định giữ một lượt tới hai phút, trong lúc đó mọi lần nộp ảnh bị từ chối dù AI đã khỏe. Đổi lại mỗi
 *       breaker tự đếm lỗi của mình: OCR lỗi không làm thẩm định ngừng gọi và ngược lại.</li>
 *   <li>Mọi lời gọi đi qua token client-credentials của Policy: job OCR, thẩm định và proxy OCR cùng một chủ sở hữu
 *       bên AI, nên AI cho đọc lại job của chính Policy và chặn mọi chủ sở hữu khác.</li>
 *   <li>Lỗi tạm thời (mạng, timeout, 5xx, 429, token) → {@link ExternalServiceUnavailableException}, được circuit
 *       breaker đếm; câu trả lời nghiệp vụ (409, 413, 415, 422) không được đếm là AI hỏng.</li>
 * </ul>
 */
public class AiServiceClient implements InvoiceOcrPort, ClaimAssessmentPort {

    static final String SERVICE = "ai-service";
    private static final Duration DEFAULT_RETRY_AFTER = Duration.ofSeconds(5);
    /** Mã lỗi AI ghi vào {@code failure_code VARCHAR(60)}: chỉ nhận dạng mã, không nhận văn bản tùy ý. */
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_.-]{1,56}");

    private final RestClient fast;
    private final RestClient slow;
    private final CircuitBreaker ocrBreaker;
    private final CircuitBreaker assessBreaker;
    private final ClaimAssessmentJson assessments;
    private final ObjectMapper json;

    public AiServiceClient(
            RestClient fast,
            RestClient slow,
            CircuitBreaker ocrBreaker,
            CircuitBreaker assessBreaker,
            ClaimAssessmentJson assessments,
            ObjectMapper json) {
        this.fast = Objects.requireNonNull(fast);
        this.slow = Objects.requireNonNull(slow);
        this.ocrBreaker = Objects.requireNonNull(ocrBreaker);
        this.assessBreaker = Objects.requireNonNull(assessBreaker);
        this.assessments = Objects.requireNonNull(assessments);
        this.json = Objects.requireNonNull(json);
    }

    // ------------------------------------------------------------------ OCR

    @Override
    public UUID submit(byte[] image, InvoiceType type) {
        // Không dùng MultipartBodyBuilder: nó cần Reactive Streams, service MVC không có trên classpath.
        // Phần ảnh phải có filename: FastAPI chỉ coi phần có filename là file (UploadFile).
        HttpHeaders imageHeaders = new HttpHeaders();
        imageHeaders.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        MultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();
        parts.add("image", new HttpEntity<>(new ByteArrayResource(image) {
            @Override
            public String getFilename() {
                return "invoice";
            }
        }, imageHeaders));
        parts.add("invoiceType", type.name());
        return call(ocrBreaker, () -> fast.post()
                .uri("/v1/ocr/invoices")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(parts)
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    String text = read(response);
                    if (status.value() == 202) {
                        return UUID.fromString(tree(text).path("jobId").asText());
                    }
                    if (status.value() == 413 || status.value() == 415 || status.value() == 422) {
                        throw new ImageRejectedException(status.value(), problemCode(text));
                    }
                    throw unexpected(status, response, text);
                }));
    }

    @Override
    public OcrJobState state(UUID jobId) {
        return call(ocrBreaker, () -> fast.get()
                .uri("/v1/ocr/jobs/{jobId}", jobId)
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    String text = read(response);
                    if (status.value() == 404) {
                        return new OcrJobState.Missing();
                    }
                    if (status.value() != 200) {
                        throw unexpected(status, response, text);
                    }
                    JsonNode job = tree(text);
                    return switch (job.path("status").asText()) {
                        case "PENDING", "PROCESSING" -> new OcrJobState.Pending(retryAfter(response));
                        case "SUCCEEDED" -> new OcrJobState.Succeeded(invoice(job.path("result")));
                        case "FAILED" -> new OcrJobState.Failed(code(job.path("failureReason").asText(null)));
                        default -> throw new IllegalStateException("Trạng thái job OCR lạ: " + job.path("status"));
                    };
                }));
    }

    /**
     * Chỉ lấy bộ ba định danh và kết quả tra cứu; phần còn lại của JSON OCR không vào Policy. {@code asText(null)} trả
     * {@code null} cho cả trường thiếu lẫn JSON {@code null}: AI đã dọn kết quả hay không đọc được số đều ra
     * {@code MISSING}, không thành chuỗi "null" giống nhau giữa các hóa đơn.
     */
    private static InvoiceIdentity invoice(JsonNode result) {
        JsonNode extraction = result.path("extraction");
        return InvoiceIdentity.from(
                extraction.path("seller_tax_code").asText(null),
                extraction.path("invoice_symbol").asText(null),
                extraction.path("invoice_no").asText(null),
                result.path("verification").path("status").asText(null));
    }

    @Override
    public Optional<OcrJobDocument> document(UUID jobId) {
        return call(ocrBreaker, () -> fast.get()
                .uri("/v1/ocr/jobs/{jobId}", jobId)
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    String text = read(response);
                    if (status.value() == 404) {
                        return Optional.<OcrJobDocument>empty();
                    }
                    if (status.value() != 200) {
                        throw unexpected(status, response, text);
                    }
                    JsonNode job = tree(text);
                    boolean purged = !job.path("purgedAt").isNull() && !job.path("purgedAt").isMissingNode();
                    return Optional.of(new OcrJobDocument(text, purged));
                }));
    }

    // ------------------------------------------------------------------ thẩm định

    @Override
    public AssessOutcome assess(AssessRequest r) {
        String body = assessBody(r);
        return call(assessBreaker, () -> slow.post()
                .uri("/v1/claims/assess")
                .header("Idempotency-Key", r.idempotencyKey())
                .contentType(MediaType.APPLICATION_JSON)
                .body(body)
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    String text = read(response);
                    return switch (status.value()) {
                        case 201 -> new AssessOutcome.Assessed(parse(text));
                        case 409 -> new AssessOutcome.NotReady(retryAfter(response));
                        // 400 (khóa sai dạng) và 422 là lỗi của chính yêu cầu: gửi lại y nguyên cũng hỏng như vậy
                        case 400, 422 -> new AssessOutcome.Rejected(problemCode(text));
                        default -> throw unexpected(status, response, text);
                    };
                }));
    }

    /** 201 sai hợp đồng là lỗi phía AI: đếm như AI hỏng (thử lại theo backoff rồi FAILED), không làm sập job. */
    private com.insurbank.policy.domain.model.Assessment parse(String text) {
        try {
            return assessments.parseAssessment(text);
        } catch (IllegalArgumentException e) {
            throw new RestClientException("AI trả báo cáo thẩm định sai hợp đồng", e);
        }
    }

    /** Body theo {@code AssessClaimRequest}: tiền là chuỗi thập phân, thời điểm có offset, không trường lạ. */
    String assessBody(AssessRequest r) {
        ObjectNode root = json.createObjectNode();
        root.put("claimId", r.claimId());
        root.put("productVersion", r.productVersion());
        root.put("ocrJobId", r.ocrJobId().toString());
        ObjectNode policy = root.putObject("policy");
        policy.put("effectiveAt", r.effectiveAt().toString());
        Money used = r.inpatientUsed();
        policy.put("inpatientUsed", used == null ? null : used.amount().setScale(Money.SCALE).toPlainString());
        if (r.incident() != null) {
            root.set("incident", assessments.incidentNode(r.incident()));
        }
        ObjectNode history = root.putObject("history");
        BehaviorFeatures b = r.behavior();
        if (b == null) {
            history.putNull("behavior");
        } else {
            ObjectNode behavior = history.putObject("behavior");
            behavior.put("accountAgeDays", b.accountAgeDays());
            behavior.put("salaryCredits3m", b.salaryCredits3m());
            behavior.put("thirdPartyCreditBeforePremium", b.thirdPartyCreditBeforePremium());
        }
        if (r.duplicateOfClaimId() != null) {
            history.put("duplicateOfClaimId", r.duplicateOfClaimId());
        }
        return root.toString();
    }

    // ------------------------------------------------------------------ hạ tầng

    private static <T> T call(CircuitBreaker breaker, Supplier<T> request) {
        try {
            return breaker.executeSupplier(() -> {
                try {
                    return request.get();
                } catch (RestClientException | OAuth2AuthorizationException e) {
                    // RestClientException: mạng, timeout, body không đọc được; OAuth2: không lấy được token dịch vụ
                    throw new ExternalServiceUnavailableException(SERVICE, null, e);
                }
            });
        } catch (CallNotPermittedException e) {
            throw new ExternalServiceUnavailableException(SERVICE, null, e);
        }
    }

    /** 5xx, 429, 401/403 (token) và mọi mã ngoài hợp đồng: thử lại sau. */
    private static ExternalServiceUnavailableException unexpected(
            HttpStatusCode status, ClientHttpResponse response, String body) {
        Duration retryAfter = status.value() == 503 || status.value() == 429 ? retryAfter(response) : null;
        return new ExternalServiceUnavailableException(SERVICE, retryAfter,
                new IllegalStateException("HTTP " + status.value() + " " + abbreviate(body)));
    }

    static Duration retryAfter(ClientHttpResponse response) {
        String value = response.getHeaders().getFirst("Retry-After");
        if (value != null && value.matches("\\d{1,5}")) {
            return Duration.ofSeconds(Math.max(1, Long.parseLong(value)));
        }
        return DEFAULT_RETRY_AFTER;
    }

    private String problemCode(String body) {
        JsonNode problem = tree(body);
        String code = problem.path("code").asText(null);
        if (code == null) {
            String type = problem.path("type").asText("");
            code = type.substring(type.lastIndexOf('/') + 1);
        }
        return code(code);
    }

    private static String code(String raw) {
        return raw != null && CODE.matcher(raw).matches() ? raw : "AI_UNKNOWN_ERROR";
    }

    private JsonNode tree(String text) {
        try {
            return json.readTree(text == null || text.isBlank() ? "{}" : text);
        } catch (JsonProcessingException e) {
            throw new RestClientException("AI trả body không phải JSON", e);
        }
    }

    private static String read(ClientHttpResponse response) throws IOException {
        return StreamUtils.copyToString(response.getBody(), StandardCharsets.UTF_8);
    }

    private static String abbreviate(String text) {
        return text == null ? "" : text.length() <= 200 ? text : text.substring(0, 200) + "...";
    }
}
