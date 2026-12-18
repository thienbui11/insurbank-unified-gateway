package com.insurbank.policy.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.policy.support.AbstractPolicyIT;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * {@code POST /v1/claims/{claimId}/approval} qua HTTP (MockMvc + JWT giả) trên PostgreSQL thật. Bằng chứng cho ca E2
 * (khóa theo policyId), idempotency (ADR-0006) và quyền duyệt theo Fraud Score.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class ClaimApprovalApiIT extends AbstractPolicyIT {

    private static final String AUTO = ClaimController.SCOPE_APPROVE_AUTO;
    private static final String MANUAL = ClaimController.SCOPE_APPROVE;
    private static final String CLIENT = "claim-api";

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    private UUID e2Policy() {
        insertHealthBenefitLimits();
        UUID policy = insertPolicy("ACTIVE", 30);
        insertInpatientUsage(policy, "92000000");
        return policy;
    }

    private static String claimId() {
        return "CLM-IT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    private static String key() {
        return "idem-" + UUID.randomUUID();
    }

    private String body(UUID policy, String benefit, String amount, String aiDecision, int fraudScore) {
        try {
            return json.writeValueAsString(Map.of(
                    "policyId", policy.toString(),
                    "benefit", benefit,
                    "eventDate", "2026-11-02",
                    "claimedAmount", Map.of("amount", amount, "currency", "VND"),
                    "proposedAmount", Map.of("amount", amount, "currency", "VND"),
                    "aiDecision", aiDecision,
                    "citedClauses", List.of("SK-4.1"),
                    "fraudScore", fraudScore));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static MockHttpServletRequestBuilder approve(String claimId, String key, String body, String scope) {
        return post("/v1/claims/" + claimId + "/approval")
                .header(ClaimController.IDEMPOTENCY_KEY, key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body)
                .with(jwt().jwt(j -> j.subject("u-reviewer-07").claim("azp", CLIENT))
                        .authorities(new SimpleGrantedAuthority(scope)));
    }

    private int claimApprovedEvents(UUID policy) {
        return count("SELECT count(*) FROM policy.outbox_event WHERE event_type = 'ClaimApproved' AND aggregate_id = ?",
                policy);
    }

    // ------------------------------------------------------------------ E2

    @Test
    @DisplayName("E2: 50 luồng duyệt đồng thời 2 claim (15 và 6 triệu) khi còn 8 triệu → tổng chi đúng 8 triệu")
    void shouldNeverExceedLimitUnderConcurrentApprovals() throws Exception {
        UUID policy = e2Policy();
        String claimA = claimId();
        String claimB = claimId();
        String keyA = key();
        String keyB = key();
        String bodyA = body(policy, "INPATIENT", "15000000", "APPROVE", 0);
        String bodyB = body(policy, "INPATIENT", "6000000", "APPROVE", 0);

        int threads = 50;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MockHttpServletResponse>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                boolean a = i % 2 == 0;
                futures.add(pool.submit(() -> {
                    start.await();
                    // Mỗi claim được gửi lặp 25 lần với cùng khóa: client retry, Gateway retry, pod chạy song song
                    return mvc.perform(a ? approve(claimA, keyA, bodyA, AUTO) : approve(claimB, keyB, bodyB, AUTO))
                            .andReturn()
                            .getResponse();
                }));
            }
            start.countDown();
        }

        Map<String, List<JsonNode>> byClaim = new java.util.HashMap<>();
        for (Future<MockHttpServletResponse> f : futures) {
            MockHttpServletResponse response = f.get();
            assertThat(response.getStatus()).as(response.getContentAsString()).isEqualTo(201);
            JsonNode node = json.readTree(response.getContentAsString());
            byClaim.computeIfAbsent(node.get("claimId").asText(), k -> new ArrayList<>()).add(node);
        }
        // Mọi lần gửi lặp của một claim nhận cùng một quyết định
        byClaim.values().forEach(responses -> assertThat(responses.stream()
                        .map(n -> n.get("status").asText() + "/" + n.at("/approvedAmount/amount").asText())
                        .collect(Collectors.toSet()))
                .hasSize(1));

        assertThat(count("SELECT count(*) FROM policy.claim WHERE policy_id = ?", policy)).isEqualTo(2);
        BigDecimal approvedTotal = jdbc.queryForObject(
                "SELECT sum(approved_amount) FROM policy.claim WHERE policy_id = ?", BigDecimal.class, policy);
        assertThat(approvedTotal).isEqualByComparingTo("8000000");
        assertThat(inpatientUsed(policy)).isEqualByComparingTo("100000000");
        assertThat(claimApprovedEvents(policy)).isEqualTo(
                count("SELECT count(*) FROM policy.claim WHERE policy_id = ? AND status = 'APPROVED'", policy));
        BigDecimal eventTotal = jdbc.queryForObject("""
                SELECT sum((payload ->> 'approvedAmount')::numeric) FROM policy.outbox_event
                WHERE event_type = 'ClaimApproved' AND aggregate_id = ?
                """, BigDecimal.class, policy);
        assertThat(eventTotal).as("tiền trong sự kiện = tiền trừ hạn mức").isEqualByComparingTo("8000000");
    }

    @Test
    @DisplayName("CHECK used_amount <= limit_amount là lưới cuối: SQL sai cũng không vượt được hạn mức")
    void shouldRejectUsageAboveLimitAtDatabaseLevel() {
        UUID policy = e2Policy();

        assertThatThrownBy(() -> jdbc.update(
                        "UPDATE policy.claim_limit SET used_amount = used_amount + 8000000.01 WHERE policy_id = ?",
                        policy))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // ------------------------------------------------------------------ idempotency

    @Test
    @DisplayName("Gửi lại cùng khóa trả y hệt; cùng khóa khác nội dung 422; khóa mới cho claim đã quyết định 409")
    void shouldReplayAndRejectConflictingRequests() throws Exception {
        UUID policy = e2Policy();
        String claim = claimId();
        String key = key();

        String first = mvc.perform(approve(claim, key, body(policy, "INPATIENT", "15000000", "APPROVE", 0), AUTO))
                .andExpect(status().isCreated())
                .andExpect(header().string(ClaimController.REPLAYED, "false"))
                .andExpect(jsonPath("$.status").value("APPROVED"))
                .andExpect(jsonPath("$.decision").value("PARTIAL"))
                .andExpect(jsonPath("$.approvedAmount.amount").value("8000000.00"))
                .andExpect(jsonPath("$.remainingLimit.amount").value("0.00"))
                .andExpect(jsonPath("$.approvedBy").value("system:auto"))
                .andReturn()
                .getResponse()
                .getContentAsString();

        // "15000000.00" và "15000000" là cùng nội dung sau chuẩn hóa
        String replay = mvc.perform(approve(claim, key, body(policy, "INPATIENT", "15000000.00", "APPROVE", 0), AUTO))
                .andExpect(status().isCreated())
                .andExpect(header().string(ClaimController.REPLAYED, "true"))
                .andReturn()
                .getResponse()
                .getContentAsString();
        assertThat(json.readTree(replay)).isEqualTo(json.readTree(first));

        mvc.perform(approve(claim, key, body(policy, "INPATIENT", "14000000", "APPROVE", 0), AUTO))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        mvc.perform(approve(claim, key(), body(policy, "INPATIENT", "15000000", "APPROVE", 0), AUTO))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CLAIM_ALREADY_DECIDED"))
                .andExpect(jsonPath("$.type").value("https://insurbank.dev/problems/claim-already-decided"))
                .andExpect(jsonPath("$.decision.approvedAmount.amount").value("8000000.00"));

        assertThat(claimApprovedEvents(policy)).isEqualTo(1);
        assertThat(inpatientUsed(policy)).isEqualByComparingTo("100000000");
    }

    @Test
    @DisplayName("Hết hạn mức: 201 với status REJECTED, không có sự kiện chi tiền")
    void shouldRecordRejectionWhenLimitExhausted() throws Exception {
        insertHealthBenefitLimits();
        UUID policy = insertPolicy("ACTIVE", 30);
        insertInpatientUsage(policy, "100000000");

        mvc.perform(approve(claimId(), key(), body(policy, "INPATIENT", "6000000", "APPROVE", 0), AUTO))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("REJECTED"))
                .andExpect(jsonPath("$.rejectionReason").value("LIMIT_EXHAUSTED"))
                .andExpect(jsonPath("$.approvedAmount.amount").value("0.00"));

        assertThat(claimApprovedEvents(policy)).isZero();
    }

    // ------------------------------------------------------------------ quyền duyệt

    @Test
    @DisplayName("Token không có scope duyệt claim → 403")
    void shouldForbidTokenWithoutApprovalScope() throws Exception {
        UUID policy = e2Policy();

        String readOnly = "SCOPE_policies:read";
        mvc.perform(approve(claimId(), key(), body(policy, "INPATIENT", "1000000", "APPROVE", 0), readOnly))
                .andExpect(status().isForbidden());
        assertThat(count("SELECT count(*) FROM policy.claim WHERE policy_id = ?", policy)).isZero();
    }

    @Test
    @DisplayName("Fraud Score 30: kênh tự động bị từ chối (403), người duyệt thì được và claim ghi id người duyệt")
    void shouldRequireHumanApproverFromFraudScoreThirty() throws Exception {
        insertHealthBenefitLimits();
        UUID policy = insertPolicy("ACTIVE", 30);
        String claim = claimId();

        mvc.perform(approve(claim, key(), body(policy, "OUTPATIENT", "960000", "APPROVE", 30), AUTO))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("MANUAL_APPROVAL_REQUIRED"));

        mvc.perform(approve(claim, key(), body(policy, "OUTPATIENT", "960000", "APPROVE", 30), MANUAL))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.approvedBy").value("u-reviewer-07"))
                .andExpect(jsonPath("$.remainingLimit").doesNotExist());
    }

    @Test
    @DisplayName("Fraud Score 60 → SIU, kể cả người duyệt")
    void shouldRefuseSiuCase() throws Exception {
        UUID policy = e2Policy();

        mvc.perform(approve(claimId(), key(), body(policy, "INPATIENT", "1350000", "APPROVE", 60), MANUAL))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("SIU_REFERRAL_REQUIRED"));
    }

    // ------------------------------------------------------------------ đầu vào và hợp đồng

    @Test
    void shouldRejectNonApprovableAiDecision() throws Exception {
        UUID policy = e2Policy();

        mvc.perform(approve(claimId(), key(), body(policy, "INPATIENT", "1000000", "MANUAL_REVIEW", 10), MANUAL))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("AI_DECISION_NOT_APPROVABLE"));
    }

    @Test
    void shouldRequireIdempotencyKey() throws Exception {
        UUID policy = e2Policy();

        mvc.perform(post("/v1/claims/" + claimId() + "/approval")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(policy, "INPATIENT", "1000000", "APPROVE", 0))
                        .with(jwt().authorities(new SimpleGrantedAuthority(AUTO))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_REQUIRED_INPUT"));
    }

    @Test
    void shouldRejectInvalidBody() throws Exception {
        UUID policy = e2Policy();

        mvc.perform(approve(claimId(), key(), body(policy, "DENTAL", "1000000", "APPROVE", 0), AUTO))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.detail").value("Field không hợp lệ: benefit"));
    }

    @Test
    void shouldRefuseBenefitOfAnotherLineOfBusinessAndLapsedPolicy() throws Exception {
        UUID policy = e2Policy();
        mvc.perform(approve(claimId(), key(), body(policy, "MOTOR", "1000000", "APPROVE", 0), AUTO))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("BENEFIT_NOT_COVERED"));

        UUID lapsed = insertPolicy("LAPSED", 30);
        mvc.perform(approve(claimId(), key(), body(lapsed, "INPATIENT", "1000000", "APPROVE", 0), AUTO))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("POLICY_NOT_IN_FORCE"));

        mvc.perform(approve(claimId(), key(), body(UUID.randomUUID(), "INPATIENT", "1000000", "APPROVE", 0), AUTO))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("POLICY_NOT_FOUND"));
    }
}
