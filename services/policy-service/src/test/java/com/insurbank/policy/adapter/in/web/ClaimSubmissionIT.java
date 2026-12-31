package com.insurbank.policy.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.policy.application.port.in.ProcessClaimSubmissionsUseCase;
import com.insurbank.policy.application.port.in.ProcessClaimSubmissionsUseCase.Outcome;
import com.insurbank.policy.domain.model.InvoiceFingerprint;
import com.insurbank.policy.support.AbstractPolicyIT;
import com.insurbank.policy.support.ServiceStubs;
import com.insurbank.policy.support.ServiceStubs.Recorded;
import com.insurbank.policy.support.ServiceStubs.Reply;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMultipartHttpServletRequestBuilder;

/**
 * Hồ sơ nộp qua web (Tuần 10) qua HTTP thật của Policy (MockMvc + JWT giả) trên PostgreSQL thật, với AI, Payment và
 * endpoint token giả bằng {@link ServiceStubs}. Job không tự chạy (profile test): test gọi
 * {@link ProcessClaimSubmissionsUseCase#processNext()} như một lượt của job, nhiều luồng = nhiều pod.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class ClaimSubmissionIT extends AbstractPolicyIT {

    private static final ServiceStubs STUBS = new ServiceStubs();
    private static final String SUBMIT = "SCOPE_claims:submit";
    private static final String APPROVE = "SCOPE_claims:approve";
    private static final byte[] PNG = pngBytes();

    @DynamicPropertySource
    static void stubProperties(DynamicPropertyRegistry registry) {
        registry.add("insurbank.ai.base-url", STUBS::baseUrl);
        registry.add("insurbank.payment.base-url", STUBS::baseUrl);
        registry.add("spring.security.oauth2.client.provider.insurbank.token-uri", () -> STUBS.baseUrl() + "/token");
        registry.add("spring.security.oauth2.client.registration.policy-service.client-secret", () -> "it-secret");
    }

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private ProcessClaimSubmissionsUseCase job;

    @BeforeEach
    void isolate() {
        STUBS.reset();
        // Hồ sơ của test trước không được đến hạn trong test này (job nhận hồ sơ cũ nhất trước)
        jdbc.update("""
                UPDATE policy.claim_submission
                SET status = 'FAILED', failure_code = 'IT_CLEANUP', next_attempt_at = NULL,
                    lease_token = NULL, lease_until = NULL
                WHERE status IN ('OCR_PENDING', 'ASSESSING')
                """);
    }

    // ------------------------------------------------------------------ hỗ trợ

    private UUID healthPolicy(String status) {
        UUID policy = insertPolicy(status, 30);
        insertHealthBenefitLimits();
        jdbc.update("UPDATE policy.product SET rules_version = 'SK-2026.1' WHERE code = 'HEALTH_IT'");
        return policy;
    }

    private static byte[] pngBytes() {
        byte[] bytes = new byte[256];
        byte[] signature = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};
        System.arraycopy(signature, 0, bytes, 0, signature.length);
        for (int i = signature.length; i < bytes.length; i++) {
            bytes[i] = (byte) i;
        }
        return bytes;
    }

    private static String key() {
        return "idem-" + UUID.randomUUID();
    }

    private static MockMultipartHttpServletRequestBuilder submit(UUID policy, String key, byte[] image, String scope) {
        MockMultipartHttpServletRequestBuilder request = multipart("/v1/claims");
        request.file(new MockMultipartFile("image", "invoice.png", "image/png", image))
                .param("policyId", policy.toString())
                .param("benefit", "INPATIENT")
                .param("eventDate", "2026-11-02")
                .header(ClaimController.IDEMPOTENCY_KEY, key)
                .with(jwt().jwt(j -> j.subject("u-officer-01").claim("azp", "insurbank-web"))
                        .authorities(new SimpleGrantedAuthority(scope)));
        return request;
    }

    private String submitted(UUID policy) throws Exception {
        MvcResult result = mvc.perform(submit(policy, key(), PNG, SUBMIT))
                .andExpect(status().isAccepted())
                .andReturn();
        return json.readTree(result.getResponse().getContentAsString()).get("claimId").asText();
    }

    private static MockHttpServletRequestBuilder review(String claimId, String key, String body, String scope) {
        return review(claimId, key, body, "u-reviewer-07", scope);
    }

    private static MockHttpServletRequestBuilder review(
            String claimId, String key, String body, String subject, String... scopes) {
        return post("/v1/claims/" + claimId + "/review")
                .header(ClaimController.IDEMPOTENCY_KEY, key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .with(jwt().jwt(j -> j.subject(subject).claim("azp", "insurbank-web"))
                        .authorities(AuthorityUtils.createAuthorityList(scopes)));
    }

    private JsonNode view(String claimId) throws Exception {
        MvcResult result = mvc.perform(get("/v1/claims/" + claimId)
                        .with(jwt().jwt(j -> j.subject("u-reviewer-07")).authorities(new SimpleGrantedAuthority(APPROVE))))
                .andExpect(status().isOk())
                .andReturn();
        return json.readTree(result.getResponse().getContentAsString());
    }

    private String submissionStatus(String claimId) {
        return jdbc.queryForObject("SELECT status FROM policy.claim_submission WHERE claim_id = ?", String.class,
                claimId);
    }

    private Map<String, Object> submissionRow(String claimId) {
        return jdbc.queryForMap("SELECT * FROM policy.claim_submission WHERE claim_id = ?", claimId);
    }

    private int claimApprovedEvents(UUID policy) {
        return count("SELECT count(*) FROM policy.outbox_event WHERE event_type = 'ClaimApproved' AND aggregate_id = ?",
                policy);
    }

    private void makeDue(String claimId) {
        jdbc.update("UPDATE policy.claim_submission SET next_attempt_at = now() - interval '1 second' WHERE claim_id = ?",
                claimId);
    }

    /** H5: AI giữ lại số tiền (MANUAL_REVIEW, approvedAmount null), phạm vi 50 triệu, Fraud Score cho trước. */
    private void heldForReview(int fraudScore) {
        STUBS.assessDefault = request -> Reply.json(201, ServiceStubs.assessment(request, "MANUAL_REVIEW",
                "52000000.00", "50000000.00", null, fraudScore));
    }

    // ------------------------------------------------------------------ nộp → tự duyệt

    @Test
    @DisplayName("Nộp → OCR → thẩm định → tự duyệt: một claim APPROVED, một ClaimApproved, lịch sử đủ bước")
    void shouldAutoApproveCleanSubmissionEndToEnd() throws Exception {
        UUID policy = healthPolicy("ACTIVE");

        MvcResult accepted = mvc.perform(submit(policy, key(), PNG, SUBMIT))
                .andExpect(status().isAccepted())
                .andExpect(header().string(ClaimController.REPLAYED, "false"))
                .andExpect(jsonPath("$.status").value("OCR_PENDING"))
                .andReturn();
        String claimId = json.readTree(accepted.getResponse().getContentAsString()).get("claimId").asText();
        assertThat(accepted.getResponse().getHeader("Location")).isEqualTo("/v1/claims/" + claimId);
        assertThat(claimId).matches("CLM-\\d{4}-[0-9A-F]{12}");

        assertThat(job.processNext()).contains(Outcome.AUTO_APPROVED);

        assertThat(submissionStatus(claimId)).isEqualTo("APPROVED");
        assertThat(claimApprovedEvents(policy)).isEqualTo(1);
        assertThat(inpatientUsed(policy)).isEqualByComparingTo("21838000");
        Map<String, Object> row = submissionRow(claimId);
        assertThat(row).containsEntry("invoice_check", "VERIFIED");
        assertThat(row.get("invoice_fingerprint")).isEqualTo(InvoiceFingerprint.of(ServiceStubs.TAX_CODE,
                ServiceStubs.SYMBOL, ServiceStubs.invoiceNo((UUID) row.get("ocr_job_id"))).orElseThrow().value());
        JsonNode view = view(claimId);
        assertThat(view.get("behaviorStatus").asText()).isEqualTo("PROVIDED");
        assertThat(view.at("/assessment/report/decision").asText()).isEqualTo("APPROVE");
        assertThat(view.at("/decision/status").asText()).isEqualTo("APPROVED");
        assertThat(view.at("/decision/approvedBy").asText()).isEqualTo("system:auto");
        assertThat(view.get("reviewedBy").asText()).isEqualTo("system:auto");
        assertThat(jdbc.queryForList("""
                        SELECT coalesce(h.from_status, '-') || '>' || h.to_status || ' ' || h.changed_by
                        FROM policy.claim_submission_history h JOIN policy.claim_submission s ON s.id = h.submission_id
                        WHERE s.claim_id = ? ORDER BY h.id
                        """, String.class, claimId))
                .containsExactly(
                        "->OCR_PENDING u-officer-01",
                        "OCR_PENDING>AWAITING_REVIEW system:claim-submission",
                        "AWAITING_REVIEW>APPROVED system:auto");
        // Không còn gì đến hạn
        assertThat(job.processNext()).isEmpty();
    }

    @Test
    @DisplayName("Client gọi AI đúng hợp đồng: token dịch vụ, Content-Length cho multipart, body assess có offset")
    void shouldCallAiAndPaymentWithServiceTokenAndContract() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        insertInpatientUsage(policy, "12000000");
        String claimId = submitted(policy);

        job.processNext();

        Recorded upload = STUBS.requests("POST", "/v1/ocr/invoices").getFirst();
        assertThat(upload.header("Authorization")).isEqualTo("Bearer " + ServiceStubs.TOKEN);
        assertThat(upload.header("Content-Length")).isEqualTo(String.valueOf(upload.body().length));
        assertThat(upload.text()).contains("name=\"invoiceType\"", "HOSPITAL", "name=\"image\"");

        Recorded assess = STUBS.requests("POST", "/v1/claims/assess").getFirst();
        assertThat(assess.header("Idempotency-Key")).matches("claim:" + claimId + ":assess:[0-9a-f]{16}");
        assertThat(assess.header("X-Correlation-Id")).isEqualTo(claimId);
        JsonNode body = json.readTree(assess.body());
        assertThat(body.get("productVersion").asText()).isEqualTo("SK-2026.1");
        assertThat(body.at("/policy/effectiveAt").asText()).isEqualTo("2026-01-01T00:00+07:00");
        assertThat(body.at("/policy/inpatientUsed").asText()).isEqualTo("12000000.00");
        assertThat(body.at("/history/behavior/salaryCredits3m").asInt()).isEqualTo(3);

        Recorded features = STUBS.requests("GET", "/v1/accounts/").getFirst();
        assertThat(features.path()).isEqualTo("/v1/accounts/ACCTKN-IT-" + policy + "/behavior-features?asOf=2026-11-02");
        // Token client-credentials được cache (cả giữa các test cùng context): 4 lời gọi, xin token nhiều nhất một lần
        assertThat(STUBS.requests).hasSizeGreaterThanOrEqualTo(4);
        assertThat(STUBS.tokenCalls.get()).isLessThanOrEqualTo(1);
    }

    @Test
    void shouldReplaySubmissionWithSameKeyAndRejectReusedKey() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String key = key();
        String first = json.readTree(mvc.perform(submit(policy, key, PNG, SUBMIT))
                .andExpect(status().isAccepted()).andReturn().getResponse().getContentAsString()).get("claimId").asText();

        mvc.perform(submit(policy, key, PNG, SUBMIT))
                .andExpect(status().isAccepted())
                .andExpect(header().string(ClaimController.REPLAYED, "true"))
                .andExpect(jsonPath("$.claimId").value(first));
        byte[] other = PNG.clone();
        other[200] = 0;
        mvc.perform(submit(policy, key, other, SUBMIT))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        assertThat(count("SELECT count(*) FROM policy.claim_submission WHERE policy_id = ?", policy)).isEqualTo(1);
    }

    @Test
    @DisplayName("Hợp đồng mất hiệu lực, ảnh không phải PNG/JPEG: từ chối trước khi gọi AI")
    void shouldRefuseBeforeCallingAi() throws Exception {
        UUID lapsed = healthPolicy("LAPSED");
        mvc.perform(submit(lapsed, key(), PNG, SUBMIT))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("POLICY_NOT_IN_FORCE"));
        UUID active = healthPolicy("ACTIVE");
        mvc.perform(submit(active, key(), "GIF89a not an invoice".getBytes(), SUBMIT))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("UNSUPPORTED_IMAGE_TYPE"));

        assertThat(STUBS.requests("POST", "/v1/ocr/invoices")).isEmpty();
    }

    @Test
    void shouldAnswer503WithRetryAfterWhenAiIsDownAtSubmit() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        STUBS.ocrSubmitFailure = Reply.problem(503, "unavailable").withHeader("Retry-After", "7");

        mvc.perform(submit(policy, key(), PNG, SUBMIT))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "7"))
                .andExpect(jsonPath("$.code").value("AI_UNAVAILABLE"));

        assertThat(count("SELECT count(*) FROM policy.claim_submission WHERE policy_id = ?", policy)).isZero();
    }

    @Test
    void shouldRequireScopes() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        mvc.perform(submit(policy, key(), PNG, APPROVE)).andExpect(status().isForbidden());
        String claimId = submitted(policy);
        mvc.perform(review(claimId, key(), "{\"decision\":\"REJECT\"}", SUBMIT)).andExpect(status().isForbidden());
    }

    /** HEAD: Spring trả lời bằng hàm xử lý GET, nên luật chỉ ghi GET sẽ để lọt nó xuống {@code authenticated()}. */
    @ParameterizedTest
    @CsvSource({"GET, ''", "HEAD, ''", "GET, /ocr", "HEAD, /ocr"})
    @DisplayName("Thiếu scope hồ sơ thì không dò được hồ sơ có tồn tại, không kéo theo lần gọi AI nào")
    void shouldRefuseReadingClaimWithoutClaimScope(String method, String resource) throws Exception {
        String path = "/v1/claims/" + submitted(healthPolicy("ACTIVE")) + resource;

        for (String scope : List.of("SCOPE_payments:collect", "SCOPE_claims:approve:auto")) {
            mvc.perform(request(HttpMethod.valueOf(method), path)
                            .with(jwt().authorities(new SimpleGrantedAuthority(scope))))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(request(HttpMethod.valueOf(method), path)).andExpect(status().isUnauthorized());
        assertThat(STUBS.requests("GET", "/v1/ocr/jobs/")).isEmpty();
    }

    // ------------------------------------------------------------------ job: đồng thời, hạn giữ, lỗi

    @Test
    @DisplayName("5 pod chạy job cùng lúc trên 10 hồ sơ: mỗi hồ sơ thẩm định một lần, duyệt một lần")
    void shouldProcessEachSubmissionOnceAcrossConcurrentPods() throws Exception {
        List<UUID> policies = new ArrayList<>();
        List<String> claimIds = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            UUID policy = healthPolicy("ACTIVE");
            policies.add(policy);
            claimIds.add(submitted(policy));
        }
        STUBS.assessDelay = Duration.ofMillis(200);

        CountDownLatch start = new CountDownLatch(1);
        List<Future<Integer>> pods = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(5)) {
            for (int p = 0; p < 5; p++) {
                pods.add(pool.submit(() -> {
                    start.await();
                    int processed = 0;
                    while (job.processNext().isPresent()) {
                        processed++;
                    }
                    return processed;
                }));
            }
            start.countDown();
        }
        int total = 0;
        for (Future<Integer> pod : pods) {
            total += pod.get();
        }

        assertThat(total).isEqualTo(10);
        assertThat(STUBS.requests("POST", "/v1/claims/assess")).hasSize(10);
        for (int i = 0; i < 10; i++) {
            assertThat(submissionStatus(claimIds.get(i))).isEqualTo("APPROVED");
            assertThat(claimApprovedEvents(policies.get(i))).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("Mất hạn giữ trong lúc chờ AI (pod khác đã nhận lại): bỏ kết quả, không trừ hạn mức")
    void shouldDiscardResultWhenLeaseIsLost() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String claimId = submitted(policy);
        STUBS.duringAssess = () -> jdbc.update(
                "UPDATE policy.claim_submission SET lease_token = ? WHERE claim_id = ?", UUID.randomUUID(), claimId);

        assertThat(job.processNext()).contains(Outcome.LEASE_LOST);

        assertThat(submissionStatus(claimId)).isEqualTo("OCR_PENDING");
        assertThat(count("SELECT count(*) FROM policy.claim WHERE claim_id = ?", claimId)).isZero();
        assertThat(claimApprovedEvents(policy)).isZero();
    }

    @Test
    @DisplayName("AI 5xx: ASSESSING hẹn lại; lượt sau cùng khóa assess, AI trả bản đã lưu, duyệt đúng một lần")
    void shouldRecoverAfterAiServerError() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String claimId = submitted(policy);
        STUBS.assessScript.add(Reply.problem(500, "internal"));

        assertThat(job.processNext()).contains(Outcome.RETRY_SCHEDULED);
        assertThat(submissionStatus(claimId)).isEqualTo("ASSESSING");
        assertThat(jdbc.queryForObject("SELECT attempts FROM policy.claim_submission WHERE claim_id = ?", Integer.class,
                claimId)).isEqualTo(1);

        makeDue(claimId);
        assertThat(job.processNext()).contains(Outcome.AUTO_APPROVED);

        List<Recorded> calls = STUBS.requests("POST", "/v1/claims/assess");
        assertThat(calls).hasSize(2);
        assertThat(calls.get(1).header("Idempotency-Key")).isEqualTo(calls.get(0).header("Idempotency-Key"));
        assertThat(STUBS.requests("GET", "/v1/ocr/jobs/")).hasSize(1);
        assertThat(claimApprovedEvents(policy)).isEqualTo(1);
    }

    @Test
    @DisplayName("Payment không có tài khoản: thẩm định với behavior = null, AWAITING_REVIEW, không tự chi")
    void shouldSendToReviewWithoutBehaviorData() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String claimId = submitted(policy);
        STUBS.behavior = accountRef -> Reply.problem(404, "account-not-found");

        assertThat(job.processNext()).contains(Outcome.AWAITING_REVIEW);

        assertThat(json.readTree(STUBS.requests("POST", "/v1/claims/assess").getFirst().body())
                .at("/history/behavior").isNull()).isTrue();
        JsonNode view = view(claimId);
        assertThat(view.get("status").asText()).isEqualTo("AWAITING_REVIEW");
        assertThat(view.get("behaviorStatus").asText()).isEqualTo("UNAVAILABLE");
        assertThat(view.get("decision").isNull()).isTrue();
        assertThat(claimApprovedEvents(policy)).isZero();
    }

    @Test
    void shouldFailWithAiCodeWhenOcrResultWasPurged() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String claimId = submitted(policy);
        STUBS.assessScript.add(Reply.problem(422, "claim-ocr-result-purged"));

        assertThat(job.processNext()).contains(Outcome.FAILED_SYSTEM);

        assertThat(jdbc.queryForObject("SELECT failure_code FROM policy.claim_submission WHERE claim_id = ?",
                String.class, claimId)).isEqualTo("claim-ocr-result-purged");
    }

    // ------------------------------------------------------------------ định danh hóa đơn (ADR-0017)

    @ParameterizedTest
    @ValueSource(strings = {"NOT_FOUND", "UNAVAILABLE"})
    @DisplayName("AI đề xuất duyệt, Fraud Score 0, nhưng hóa đơn chưa tra cứu khớp → người duyệt, không tự chi")
    void shouldNotAutoApproveInvoiceThatLookupDidNotVerify(String verification) throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String claimId = submitted(policy);
        STUBS.ocrJob = jobId -> Reply.json(200, ServiceStubs.ocrJobJson(jobId, "SUCCEEDED", null,
                ServiceStubs.invoiceNo(jobId), verification));

        assertThat(job.processNext()).contains(Outcome.AWAITING_REVIEW);

        assertThat(submissionRow(claimId)).containsEntry("invoice_check", "UNVERIFIED");
        assertThat(submissionRow(claimId).get("invoice_fingerprint")).isNotNull();
        assertThat(claimApprovedEvents(policy)).isZero();
        assertThat(count("SELECT count(*) FROM policy.claim WHERE claim_id = ?", claimId)).isZero();
    }

    @Test
    @DisplayName("AI trả invoice_no = null (phiếu viết tay, ảnh mờ) → MISSING, không băm chuỗi \"null\"")
    void shouldTreatJsonNullInvoiceNumberAsMissing() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String claimId = submitted(policy);
        STUBS.ocrJob = jobId -> Reply.json(200,
                ServiceStubs.ocrJobJson(jobId, "SUCCEEDED", null, null, "NOT_ELIGIBLE"));

        assertThat(job.processNext()).contains(Outcome.AWAITING_REVIEW);

        assertThat(submissionRow(claimId)).containsEntry("invoice_check", "MISSING");
        assertThat(submissionRow(claimId).get("invoice_fingerprint")).isNull();
        assertThat(claimApprovedEvents(policy)).isZero();
    }

    @Test
    @DisplayName("AI đã dọn kết quả OCR (result = null) → MISSING, hồ sơ dừng với mã lỗi của AI")
    void shouldTreatPurgedOcrResultAsMissingInvoice() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String claimId = submitted(policy);
        STUBS.ocrJob = jobId -> Reply.json(200, ServiceStubs.ocrJobJson(jobId, "SUCCEEDED", "2026-11-10T00:00:00Z"));
        STUBS.assessScript.add(Reply.problem(422, "claim-ocr-result-purged"));

        assertThat(job.processNext()).contains(Outcome.FAILED_SYSTEM);

        assertThat(submissionRow(claimId))
                .containsEntry("invoice_check", "MISSING")
                .containsEntry("failure_code", "claim-ocr-result-purged");
    }

    @Test
    @DisplayName("Định danh hóa đơn đọc lại từ DB được: AI sập một lần, lượt sau vẫn tự duyệt mà không hỏi lại OCR")
    void shouldReuseStoredInvoiceIdentityOnRetry() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String claimId = submitted(policy);
        STUBS.assessScript.add(Reply.problem(503, "ai-down"));

        assertThat(job.processNext()).contains(Outcome.RETRY_SCHEDULED);
        assertThat(submissionRow(claimId)).containsEntry("invoice_check", "VERIFIED");
        makeDue(claimId);

        assertThat(job.processNext()).contains(Outcome.AUTO_APPROVED);
        assertThat(STUBS.requests("GET", "/v1/ocr/jobs/")).hasSize(1);
    }

    // ------------------------------------------------------------------ người duyệt

    @Test
    @DisplayName("H5: AI giữ số tiền → người duyệt phải nhập số, không vượt trần; duyệt → claim + ClaimApproved")
    void shouldLetReviewerApproveHeldClaimWithinCap() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String claimId = submitted(policy);
        heldForReview(50);
        assertThat(job.processNext()).contains(Outcome.AWAITING_REVIEW);

        mvc.perform(review(claimId, key(), "{\"decision\":\"APPROVE\"}", APPROVE))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("CLAIM_AMOUNT_REQUIRED"));
        mvc.perform(review(claimId, key(),
                        "{\"decision\":\"APPROVE\",\"approvedAmount\":{\"amount\":\"50000001\",\"currency\":\"VND\"}}",
                        APPROVE))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("CLAIM_AMOUNT_ABOVE_CAP"));

        String key = key();
        String body = "{\"decision\":\"APPROVE\",\"approvedAmount\":{\"amount\":\"45000000\",\"currency\":\"VND\"},"
                + "\"note\":\"Đã xác minh hồ sơ viện\"}";
        mvc.perform(review(claimId, key, body, APPROVE))
                .andExpect(status().isOk())
                .andExpect(header().string(ClaimController.REPLAYED, "false"))
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.reviewedBy").value("u-reviewer-07"))
                .andExpect(jsonPath("$.decision.approvedAmount.amount").value("45000000.00"))
                .andExpect(jsonPath("$.decision.approvedBy").value("u-reviewer-07"));
        mvc.perform(review(claimId, key, body, APPROVE))
                .andExpect(status().isOk())
                .andExpect(header().string(ClaimController.REPLAYED, "true"));
        mvc.perform(review(claimId, key(), "{\"decision\":\"REJECT\"}", APPROVE))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CLAIM_NOT_AWAITING_REVIEW"))
                .andExpect(jsonPath("$.status").value("APPROVED"));

        assertThat(claimApprovedEvents(policy)).isEqualTo(1);
        assertThat(inpatientUsed(policy)).isEqualByComparingTo(new BigDecimal("45000000"));
        assertThat(jdbc.queryForObject("""
                        SELECT h.reason || ' ' || h.amount || ' ' || h.currency FROM policy.claim_submission_history h
                        JOIN policy.claim_submission s ON s.id = h.submission_id
                        WHERE s.claim_id = ? AND h.to_status = 'APPROVED'
                        """, String.class, claimId))
                .isEqualTo("Đã xác minh hồ sơ viện 45000000.00 VND");
    }

    @Test
    @DisplayName("Người nộp có cả quyền duyệt: 403 khi tự duyệt hay tự từ chối, không trừ hạn mức; người khác duyệt được")
    void shouldRefuseSubmitterDecidingOwnClaim() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String claimId = submitted(policy);
        heldForReview(50);
        assertThat(job.processNext()).contains(Outcome.AWAITING_REVIEW);
        String approval =
                "{\"decision\":\"APPROVE\",\"approvedAmount\":{\"amount\":\"45000000\",\"currency\":\"VND\"}}";

        for (String body : List.of(approval, "{\"decision\":\"REJECT\"}")) {
            mvc.perform(review(claimId, key(), body, "u-officer-01", SUBMIT, APPROVE))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("CLAIM_SELF_REVIEW"));
        }

        assertThat(submissionStatus(claimId)).isEqualTo("AWAITING_REVIEW");
        assertThat(count("SELECT count(*) FROM policy.claim WHERE claim_id = ?", claimId)).isZero();
        assertThat(claimApprovedEvents(policy)).isZero();
        mvc.perform(review(claimId, key(), approval, APPROVE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewedBy").value("u-reviewer-07"));
        assertThat(claimApprovedEvents(policy)).isEqualTo(1);
    }

    @Test
    @DisplayName("CHECK ck_claim_submission_four_eyes là lưới cuối: pod bản cũ hay SQL sai cũng không ghi được")
    void shouldRejectSelfReviewAtDatabaseLevel() throws Exception {
        String claimId = submitted(healthPolicy("ACTIVE"));
        heldForReview(50);
        job.processNext();

        assertThatThrownBy(() -> jdbc.update("""
                        UPDATE policy.claim_submission SET status = 'REJECTED', rejection_reason = 'REVIEWER_REJECTED',
                               decided_at = now(), reviewed_by = submitted_by
                        WHERE claim_id = ?
                        """, claimId))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_claim_submission_four_eyes");
    }

    @Test
    void shouldLetReviewerRejectAndRefuseSiuApproval() throws Exception {
        UUID siuPolicy = healthPolicy("ACTIVE");
        String siu = submitted(siuPolicy);
        heldForReview(70);
        job.processNext();
        mvc.perform(review(siu, key(),
                        "{\"decision\":\"APPROVE\",\"approvedAmount\":{\"amount\":\"1000000\",\"currency\":\"VND\"}}",
                        APPROVE))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("CLAIM_SIU_REFERRAL"));

        mvc.perform(review(siu, key(), "{\"decision\":\"REJECT\",\"note\":\"Chuyển SIU\"}", APPROVE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("REVIEWER_REJECTED"));

        assertThat(count("SELECT count(*) FROM policy.claim WHERE claim_id = ?", siu)).isZero();
        assertThat(claimApprovedEvents(siuPolicy)).isZero();
    }

    // ------------------------------------------------------------------ hóa đơn trùng (ADR-0017)

    /** Mọi hồ sơ nộp từ đây đều là ảnh của cùng một hóa đơn đã tra cứu khớp. */
    private static void sameInvoice(String invoiceNo) {
        STUBS.ocrJob = jobId ->
                Reply.json(200, ServiceStubs.ocrJobJson(jobId, "SUCCEEDED", null, invoiceNo, "VERIFIED"));
    }

    private static String freshInvoiceNo() {
        return ServiceStubs.invoiceNo(UUID.randomUUID());
    }

    private JsonNode assessBody(int index) throws Exception {
        return json.readTree(STUBS.requests("POST", "/v1/claims/assess").get(index).body());
    }

    @Test
    @DisplayName("Nộp lại hóa đơn đã duyệt: AI nhận mã claim cũ, người duyệt bị 422, chỉ từ chối được")
    void shouldBlockApprovalOfResubmittedInvoiceAndAllowReject() throws Exception {
        String invoiceNo = freshInvoiceNo();
        sameInvoice(invoiceNo);
        String paid = submitted(healthPolicy("ACTIVE"));
        assertThat(job.processNext()).contains(Outcome.AUTO_APPROVED);

        UUID other = healthPolicy("ACTIVE");
        String again = submitted(other);
        heldForReview(50);
        assertThat(job.processNext()).contains(Outcome.AWAITING_REVIEW);

        assertThat(assessBody(0).get("history").has("duplicateOfClaimId")).isFalse();
        assertThat(assessBody(1).at("/history/duplicateOfClaimId").asText()).isEqualTo(paid);
        assertThat(view(paid).at("/invoice/check").asText()).isEqualTo("VERIFIED");
        assertThat(view(paid).at("/invoice/duplicateOfClaimId").isNull()).isTrue();
        assertThat(view(again).at("/invoice/duplicateOfClaimId").asText()).isEqualTo(paid);
        assertThat(view(again).toString()).doesNotContain(invoiceNo).doesNotContain(ServiceStubs.TAX_CODE);

        mvc.perform(review(again, key(),
                        "{\"decision\":\"APPROVE\",\"approvedAmount\":{\"amount\":\"1000000\",\"currency\":\"VND\"}}",
                        APPROVE))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("DUPLICATE_INVOICE"))
                .andExpect(jsonPath("$.detail").value("Hóa đơn này đã được chi ở claim " + paid));
        mvc.perform(review(again, key(), "{\"decision\":\"REJECT\",\"note\":\"Hóa đơn đã chi\"}", APPROVE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.invoice.duplicateOfClaimId").value(paid));
        assertThat(claimApprovedEvents(other)).isZero();
    }

    @Test
    @DisplayName("Hai hồ sơ cùng hóa đơn được thẩm định song song → một hồ sơ được chi, hồ sơ kia chờ người duyệt")
    void shouldPayOnceWhenBothSubmissionsPassAssessmentTogether() throws Exception {
        sameInvoice(freshInvoiceNo());
        UUID policyA = healthPolicy("ACTIVE");
        UUID policyB = healthPolicy("ACTIVE");
        insertInpatientUsage(policyA, "1000000");
        insertInpatientUsage(policyB, "1000000");
        String claimA = submitted(policyA);
        String claimB = submitted(policyB);
        // Cả hai đã hỏi "hóa đơn này có ai dùng chưa" trước khi bên nào kịp chi
        CyclicBarrier bothAssessing = new CyclicBarrier(2);
        STUBS.duringAssess = () -> {
            try {
                bothAssessing.await(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };

        List<Optional<Outcome>> outcomes = new ArrayList<>();
        try (ExecutorService pods = Executors.newFixedThreadPool(2)) {
            Future<Optional<Outcome>> first = pods.submit(job::processNext);
            Future<Optional<Outcome>> second = pods.submit(job::processNext);
            outcomes.add(first.get());
            outcomes.add(second.get());
        }

        assertThat(outcomes).containsExactlyInAnyOrder(
                Optional.of(Outcome.AUTO_APPROVED), Optional.of(Outcome.AWAITING_REVIEW));
        assertThat(assessBody(0).get("history").has("duplicateOfClaimId")).as("AI không biết trùng").isFalse();
        assertThat(assessBody(1).get("history").has("duplicateOfClaimId")).as("AI không biết trùng").isFalse();
        assertThat(claimApprovedEvents(policyA) + claimApprovedEvents(policyB)).isEqualTo(1);
        boolean aWon = submissionStatus(claimA).equals("APPROVED");
        assertThat(inpatientUsed(aWon ? policyB : policyA)).isEqualByComparingTo("1000000");
        JsonNode loser = view(aWon ? claimB : claimA);
        assertThat(loser.at("/assessment/decision").asText()).as("báo cáo của bên thua vẫn được lưu").isEqualTo("APPROVE");
        assertThat(loser.at("/invoice/duplicateOfClaimId").asText()).isEqualTo(aWon ? claimA : claimB);
    }

    @Test
    void shouldShowNoInvoiceBeforeOcrFinishes() throws Exception {
        String claimId = submitted(healthPolicy("ACTIVE"));

        assertThat(view(claimId).get("invoice").isNull()).isTrue();
    }

    // ------------------------------------------------------------------ proxy OCR

    @Test
    void shouldProxyOcrResultAndAnswerGoneAfterPurge() throws Exception {
        UUID policy = healthPolicy("ACTIVE");
        String claimId = submitted(policy);

        mvc.perform(get("/v1/claims/" + claimId + "/ocr")
                        .with(jwt().authorities(new SimpleGrantedAuthority(SUBMIT))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.result.extraction.invoice_type").value("HOSPITAL"));

        STUBS.ocrJob = jobId -> Reply.json(200, ServiceStubs.ocrJobJson(jobId, "SUCCEEDED", "2026-11-10T00:00:00Z"));
        mvc.perform(get("/v1/claims/" + claimId + "/ocr")
                        .with(jwt().authorities(new SimpleGrantedAuthority(APPROVE))))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("OCR_RESULT_PURGED"));
        mvc.perform(get("/v1/claims/CLM-2026-000000000000/ocr")
                        .with(jwt().authorities(new SimpleGrantedAuthority(APPROVE))))
                .andExpect(status().isNotFound());
        assertThat(Optional.ofNullable(STUBS.requests("GET", "/v1/ocr/jobs/").getFirst().header("Authorization")))
                .contains("Bearer " + ServiceStubs.TOKEN);
    }

    @Test
    void shouldNotReportOcrJobUnknownToAiAsPurged() throws Exception {
        String claimId = submitted(healthPolicy("ACTIVE"));
        STUBS.ocrJob = jobId -> Reply.problem(404, "ocr-job-not-found");

        mvc.perform(get("/v1/claims/" + claimId + "/ocr")
                        .with(jwt().authorities(new SimpleGrantedAuthority(SUBMIT))))
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code").value("OCR_RESULT_NOT_FOUND"));
    }
}
