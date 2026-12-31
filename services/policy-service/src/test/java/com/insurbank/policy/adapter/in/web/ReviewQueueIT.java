package com.insurbank.policy.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.support.AbstractPolicyIT;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.web.servlet.MockMvc;

/**
 * {@code GET /v1/claims?status=AWAITING_REVIEW} trên PostgreSQL thật. Hồ sơ chèn thẳng bằng SQL: danh sách chỉ đọc, đường
 * đi tới {@code AWAITING_REVIEW} đã có {@link ClaimSubmissionIT} kiểm.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class ReviewQueueIT extends AbstractPolicyIT {

    private static final String CLIENT = "it-review-queue";
    private static final String OFFICER = "u-officer-01";
    private static final String REVIEWER = "u-reviewer-07";
    private static final Instant T0 = Instant.parse("2026-12-31T00:00:00Z");
    private static final String ASSESSMENT = """
            {"assessmentId": "01a2baa8-78c0-7a3b-bc71-747734c636cb", "decision": "MANUAL_REVIEW", "currency": "VND",
             "claimedAmount": "1200000.00", "coveredAmount": "1200000.00", "approvedAmount": "960000.00",
             "citedClauses": ["SK-4.3"], "customerMessage": "Thư gửi khách",
             "fraud": {"score": 30, "routing": "MANUAL_REVIEW",
                       "signals": [{"code": "PROMPT_INJECTION", "weight": 30, "evidence": "Câu in trên hóa đơn"}]}}
            """;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper json;

    private UUID policy;

    /** Các IT dùng chung database: hồ sơ chờ duyệt mà lớp khác để lại phải ra khỏi hàng chờ trước khi đếm. */
    @BeforeEach
    void emptyQueue() {
        jdbc.update("""
                UPDATE policy.claim_submission
                SET status = 'REJECTED', rejection_reason = 'REVIEWER_REJECTED', decided_at = now(),
                    reviewed_by = 'it-cleanup'
                WHERE status = 'AWAITING_REVIEW'
                """);
        policy = insertPolicy("ACTIVE", 30);
    }

    /** Hồ sơ đang xử lý để lại sẽ làm sai số đo và job của lớp IT khác. */
    @AfterEach
    void removeOwnRows() {
        jdbc.update("DELETE FROM policy.claim WHERE client_id = ?", CLIENT);
        jdbc.update("DELETE FROM policy.claim_submission WHERE client_id = ?", CLIENT);
    }

    // ------------------------------------------------------------------ hỗ trợ

    private String waiting(String submittedBy, Instant createdAt) {
        return insert(UUID.randomUUID(), ClaimSubmissionStatus.AWAITING_REVIEW, submittedBy, createdAt, null);
    }

    private String insert(
            UUID id, ClaimSubmissionStatus status, String submittedBy, Instant createdAt, String fingerprint) {
        String claimId = "CLM-IT-" + UUID.randomUUID().toString().substring(0, 13).toUpperCase();
        jdbc.update("""
                INSERT INTO policy.claim_submission (id, claim_id, policy_id, benefit, event_date, invoice_type, client_id,
                    idempotency_key, request_hash, submitted_by, status, ocr_job_id, invoice_check, invoice_fingerprint,
                    assessment_id, assessment, behavior_status, failure_code, rejection_reason, next_attempt_at,
                    reviewed_by, decided_at, created_at, updated_at)
                VALUES (?, ?, ?, 'OUTPATIENT', DATE '2026-11-12', 'HOSPITAL', ?, ?, ?, ?, ?, ?, ?, ?, ?,
                    CAST(? AS jsonb), ?, ?, ?, now() + CAST(? AS interval), ?, CAST(? AS timestamptz), ?, now())
                """,
                id, claimId, policy, CLIENT, "idem-" + claimId, "a".repeat(64), submittedBy, status.name(),
                UUID.randomUUID(), fingerprint == null ? "MISSING" : "VERIFIED", fingerprint,
                status.isAssessed() ? UUID.randomUUID() : null,
                status.isAssessed() ? ASSESSMENT : null,
                status.isAssessed() ? "PROVIDED" : null,
                status == ClaimSubmissionStatus.FAILED ? "AI_UNAVAILABLE" : null,
                status == ClaimSubmissionStatus.REJECTED ? "REVIEWER_REJECTED" : null,
                status.isDue() ? "1 day" : null,
                status.isDecided() ? "u-other" : null,
                status.isDecided() ? "2026-12-31T06:00:00Z" : null,
                Timestamp.from(createdAt));
        return claimId;
    }

    private String decidedClaimWith(String fingerprint, boolean approved) {
        String claimId = "CLM-IT-" + UUID.randomUUID().toString().substring(0, 13).toUpperCase();
        jdbc.update("""
                INSERT INTO policy.claim (id, claim_id, policy_id, benefit, event_date, client_id, idempotency_key,
                    request_hash, status, decision, claimed_amount, proposed_amount, approved_amount, currency,
                    cited_clauses, fraud_score, approved_by, decided_at, invoice_fingerprint, rejection_reason)
                VALUES (?, ?, ?, 'OUTPATIENT', DATE '2026-11-12', ?, ?, ?, ?, ?, 10, 10, ?, 'VND',
                    '{SK-4.3}', 0, 'system:auto', now(), ?, ?)
                """, UUID.randomUUID(), claimId, policy, CLIENT, "idem-" + claimId, "b".repeat(64),
                approved ? "APPROVED" : "REJECTED", approved ? "APPROVE" : "REJECT", approved ? 10 : 0, fingerprint,
                approved ? null : "LIMIT_EXHAUSTED");
        return claimId;
    }

    private static JwtRequestPostProcessor caller(String subject, String scope) {
        return jwt().jwt(j -> j.subject(subject).claim("azp", "insurbank-web"))
                .authorities(new SimpleGrantedAuthority("SCOPE_" + scope));
    }

    private JsonNode queue() throws Exception {
        byte[] body = mvc.perform(get("/v1/claims").param("status", "AWAITING_REVIEW")
                        .with(caller(REVIEWER, "claims:approve")))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        return json.readTree(new String(body, StandardCharsets.UTF_8));
    }

    private static List<String> claimIds(JsonNode queue) {
        List<String> ids = new ArrayList<>();
        queue.get("items").forEach(item -> ids.add(item.get("claimId").asText()));
        return ids;
    }

    private static List<String> names(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    // ------------------------------------------------------------------ có gì, thứ tự nào

    @Test
    @DisplayName("Hồ sơ người khác nộp trước, hồ sơ tự nộp xuống cuối; trong mỗi nhóm nộp sớm nhất trước")
    void shouldListOldestFirstAndOwnClaimsLast() throws Exception {
        String newer = waiting(OFFICER, T0.plusSeconds(500));
        String own = waiting(REVIEWER, T0.plusSeconds(100));
        String older = waiting(OFFICER, T0.plusSeconds(300));

        JsonNode queue = queue();

        assertThat(claimIds(queue)).containsExactly(older, newer, own);
        assertThat(queue.get("total").asInt()).isEqualTo(3);
        assertThat(queue.get("decidable").asInt()).as("không tính hồ sơ tự nộp").isEqualTo(2);
    }

    /** 120 dòng, không phải vài dòng: ít dòng thì chúng tình cờ vẫn theo thứ tự index, bỏ {@code id} khỏi ORDER BY vẫn xanh. */
    @Test
    @DisplayName("Nộp cùng một thời điểm: xếp theo id, nên hai lần hỏi ra cùng thứ tự")
    void shouldKeepOrderOfClaimsSubmittedAtTheSameInstant() throws Exception {
        List<String> byId = new ArrayList<>();
        for (int id = 120; id > 0; id--) {
            byId.addFirst(insert(new UUID(0, id), ClaimSubmissionStatus.AWAITING_REVIEW, OFFICER, T0, null));
        }

        assertThat(claimIds(queue())).containsExactlyElementsOf(byId.subList(0, 50));
    }

    @Test
    void shouldListOnlyClaimsAwaitingReview() throws Exception {
        String awaiting = null;
        for (ClaimSubmissionStatus status : ClaimSubmissionStatus.values()) {
            String claimId = insert(UUID.randomUUID(), status, OFFICER, T0, null);
            if (status == ClaimSubmissionStatus.AWAITING_REVIEW) {
                awaiting = claimId;
            }
        }

        assertThat(claimIds(queue())).containsExactly(awaiting);
    }

    @Test
    @DisplayName("Quá 50 hồ sơ: trả 50 hồ sơ nộp sớm nhất của người khác, hai con số vẫn đếm đủ")
    void shouldReturnFiftyOldestAndCountAll() throws Exception {
        String own = waiting(REVIEWER, T0.minusSeconds(60));
        List<String> others = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            others.add(waiting(OFFICER, T0.plusSeconds(i)));
        }

        JsonNode queue = queue();

        assertThat(claimIds(queue)).containsExactlyElementsOf(others.subList(0, 50)).doesNotContain(own);
        assertThat(queue.get("total").asInt()).isEqualTo(52);
        assertThat(queue.get("decidable").asInt()).isEqualTo(51);
    }

    @Test
    void shouldAnswerEmptyQueue() throws Exception {
        assertThat(queue()).isEqualTo(json.readTree("{\"total\": 0, \"decidable\": 0, \"items\": []}"));
    }

    // ------------------------------------------------------------------ một dòng nói gì

    @Test
    @DisplayName("Hóa đơn bị hồ sơ khác dùng sau khi hồ sơ này đã vào hàng chờ: lần hỏi sau nêu ngay mã hồ sơ kia")
    void shouldNameTheClaimThatTookTheInvoiceAfterThisOneStartedWaiting() throws Exception {
        String fingerprint = "c".repeat(64);
        insert(UUID.randomUUID(), ClaimSubmissionStatus.AWAITING_REVIEW, OFFICER, T0, fingerprint);
        assertThat(queue().at("/items/0/invoice/duplicateOfClaimId").isNull()).isTrue();

        String winner = decidedClaimWith(fingerprint, true);

        assertThat(queue().at("/items/0/invoice/duplicateOfClaimId").asText()).isEqualTo(winner);
        assertThat(queue().at("/items/0/invoice/check").asText()).isEqualTo("VERIFIED");
    }

    @Test
    @DisplayName("Hồ sơ khác cùng hóa đơn nhưng đều bị từ chối: hóa đơn chưa ai dùng, không phải trùng")
    void shouldIgnoreRejectedClaimsWithTheSameInvoice() throws Exception {
        String fingerprint = "e".repeat(64);
        insert(UUID.randomUUID(), ClaimSubmissionStatus.AWAITING_REVIEW, OFFICER, T0, fingerprint);
        decidedClaimWith(fingerprint, false);
        decidedClaimWith(fingerprint, false);

        assertThat(queue().at("/items/0/invoice/duplicateOfClaimId").isNull()).isTrue();
    }

    /** VD bản Policy mới lưu một {@code decision} mà bản cũ, sau khi quay lui, chưa biết. */
    @Test
    @DisplayName("Một báo cáo không đọc được: hồ sơ đó vẫn có dòng (không có báo cáo), các hồ sơ khác không bị ảnh hưởng")
    void shouldKeepListingWhenOneReportCannotBeRead() throws Exception {
        String before = waiting(OFFICER, T0);
        String broken = waiting(OFFICER, T0.plusSeconds(1));
        String after = waiting(OFFICER, T0.plusSeconds(2));
        jdbc.update("UPDATE policy.claim_submission SET assessment = jsonb_set(assessment, '{decision}', '\"NEWER\"')"
                + " WHERE claim_id = ?", broken);

        JsonNode queue = queue();

        assertThat(claimIds(queue)).containsExactly(before, broken, after);
        assertThat(queue.get("total").asInt()).isEqualTo(3);
        assertThat(queue.at("/items/1/assessment").isNull()).isTrue();
        assertThat(names(queue.at("/items/1"))).contains("assessment", "submittedBy", "createdAt");
        assertThat(queue.at("/items/0/assessment/fraudScore").asInt()).isEqualTo(30);
        assertThat(queue.at("/items/2/assessment/fraudScore").asInt()).isEqualTo(30);
    }

    @Test
    @DisplayName("Đúng tập trường đã chốt: không báo cáo AI, chữ trên hóa đơn, mã hợp đồng, dấu vân tay, khóa idempotency")
    void shouldExposeOnlyTheAgreedFields() throws Exception {
        String fingerprint = "d".repeat(64);
        String claimId = insert(UUID.randomUUID(), ClaimSubmissionStatus.AWAITING_REVIEW, OFFICER, T0, fingerprint);

        JsonNode queue = queue();
        JsonNode item = queue.at("/items/0");

        assertThat(names(queue)).containsExactlyInAnyOrder("total", "decidable", "items");
        assertThat(names(item)).containsExactlyInAnyOrder("claimId", "status", "benefit", "eventDate", "submittedBy",
                "createdAt", "behaviorStatus", "invoice", "assessment");
        assertThat(names(item.get("invoice"))).containsExactlyInAnyOrder("check", "duplicateOfClaimId");
        assertThat(names(item.get("assessment"))).containsExactlyInAnyOrder("decision", "claimedAmount",
                "coveredAmount", "approvedAmount", "fraudScore", "citedClauses", "signals");
        assertThat(queue.toString()).doesNotContain("Thư gửi khách", "Câu in trên hóa đơn", policy.toString(),
                fingerprint, "idem-");

        assertThat(item).isEqualTo(json.valueToTree(Map.of(
                "claimId", claimId, "status", "AWAITING_REVIEW", "benefit", "OUTPATIENT", "eventDate", "2026-11-12",
                "submittedBy", OFFICER, "createdAt", "2026-12-31T00:00:00Z", "behaviorStatus", "PROVIDED",
                "invoice", item.get("invoice"),
                "assessment", Map.of(
                        "decision", "MANUAL_REVIEW",
                        "claimedAmount", Map.of("amount", "1200000.00", "currency", "VND"),
                        "coveredAmount", Map.of("amount", "1200000.00", "currency", "VND"),
                        "approvedAmount", Map.of("amount", "960000.00", "currency", "VND"),
                        "fraudScore", 30,
                        "citedClauses", List.of("SK-4.3"),
                        "signals", List.of("PROMPT_INJECTION")))));
    }

    // ------------------------------------------------------------------ ai được xem

    /** HEAD: Spring trả lời bằng hàm xử lý GET, nên luật chỉ ghi GET sẽ để lọt nó xuống {@code authenticated()}. */
    @ParameterizedTest
    @ValueSource(strings = {"GET", "HEAD"})
    @DisplayName("Chỉ người duyệt xem được danh sách, bằng GET lẫn HEAD")
    void shouldRefuseCallersWithoutApproveScope(String method) throws Exception {
        for (String scope : List.of("claims:submit", "claims:approve:auto")) {
            mvc.perform(request(HttpMethod.valueOf(method), "/v1/claims").param("status", "AWAITING_REVIEW")
                            .with(caller(OFFICER, scope)))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(request(HttpMethod.valueOf(method), "/v1/claims").param("status", "AWAITING_REVIEW"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldRejectMissingOrOtherStatus() throws Exception {
        mvc.perform(get("/v1/claims").with(caller(REVIEWER, "claims:approve")))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MISSING_REQUIRED_INPUT"));
        for (String other : List.of("APPROVED", "awaiting_review", "")) {
            mvc.perform(get("/v1/claims").param("status", other).with(caller(REVIEWER, "claims:approve")))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_STATUS"));
        }
    }
}
