package com.insurbank.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.e2e.E2eJaeger.JaegerSpan;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Date;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.extension.TestWatcher;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Luồng chi bồi thường chạy thật từ đầu đến cuối (thiết kế tuần 9), qua tiến trình thật của cả hai service:
 *
 * <pre>
 * HTTP POST /v1/claims/{id}/approval (JWT) ─▶ Policy: khóa dòng policy, trừ hạn mức, outbox ClaimApproved
 *        ─relay─▶ insurbank.claim.approved.v1 ─▶ Payment: inbox + disbursement ─▶ ngân hàng giả lập ghi có
 *                                                      ├─ mất phản hồi → UNKNOWN ─▶ job đối soát (chỉ tra cứu)
 *                                                      └─ bị từ chối → FAILED ─▶ người duyệt chi lại (ADR-0023)
 * </pre>
 *
 * <p>Test gọi API như Claim API ở tuần 10 sẽ gọi: access token client credentials với scope
 * {@code claims:approve:auto}, ký bởi {@link E2eIssuer}. Kết quả đọc ở cả ba nơi (Policy, Payment, ngân hàng). Mỗi
 * test dùng hợp đồng và tài khoản riêng.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Chi bồi thường end-to-end: HTTP duyệt → Policy → Kafka → Payment → ngân hàng")
class ClaimPayoutEndToEndIT {

    private static final AtomicInteger INVOICE_NUMBERS = new AtomicInteger(50_000_000);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final String PRODUCT = "HEALTH_E2E";
    private static final String CUSTOMER = "CUS-E2E";
    private static final String INPATIENT_LIMIT = "100000000";
    private static final String CLAIM_API_CLIENT = "claim-api";

    /** Ngân hàng giả lập ghi có tài khoản này rồi mới "mất phản hồi" ({@code insurbank.mock-bank.*}). */
    private final String lostResponseAccount = "ACCTKN-E2E-LOST-" + UUID.randomUUID();

    private final E2eEnvironment env = new E2eEnvironment();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();
    private String token;

    @RegisterExtension
    final TestWatcher dumpServiceLogsOnFailure = new TestWatcher() {
        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            env.services().forEach(service -> System.err.println(service.tail(60)));
        }
    };

    @BeforeAll
    void startEnvironment() throws Exception {
        env.start(lostResponseAccount);
        token = env.serviceToken(CLAIM_API_CLIENT, "claims:approve:auto");
        policyDb().update("""
                INSERT INTO policy.product (code, name, line_of_business) VALUES (?, 'E2E', 'HEALTH')
                ON CONFLICT (code) DO NOTHING
                """, PRODUCT);
        policyDb().update("""
                INSERT INTO policy.product_benefit_limit (product_code, benefit, limit_basis, annual_limit, currency)
                VALUES (?, 'INPATIENT', 'FIXED', ?, 'VND')
                ON CONFLICT DO NOTHING
                """, PRODUCT, new BigDecimal(INPATIENT_LIMIT));
    }

    @AfterAll
    void stopEnvironment() {
        env.close();
    }

    @AfterEach
    void noMessageEndedInDeadLetterTopic() throws Exception {
        assertThat(env.deadLetterCount()).as("số message vào DLT").isZero();
    }

    @Test
    @DisplayName("H1: duyệt 21.838.000 qua HTTP (gửi lại cùng khóa) → chi đúng một lần, số dư tăng đúng một lần")
    void shouldPayApprovedClaimExactlyOnce() throws Exception {
        BigDecimal opening = new BigDecimal("1000000.00");
        Insured insured = seedPolicy(newAccountRef(), opening);
        String claimId = claimId();
        String key = "idem-" + UUID.randomUUID();
        String body = approvalBody(insured, "21838000");

        HttpResponse<String> first = approve(policyUrl(0), claimId, key, body);
        HttpResponse<String> retried = approve(policyUrl(1), claimId, key, body);

        assertThat(first.statusCode()).as(first.body()).isEqualTo(201);
        JsonNode decision = json.readTree(first.body());
        assertThat(decision.get("status").asText()).isEqualTo("APPROVED");
        assertThat(new BigDecimal(decision.at("/approvedAmount/amount").asText())).isEqualByComparingTo("21838000");
        assertThat(retried.statusCode()).as("client retry sang pod khác").isEqualTo(201);
        assertThat(retried.headers().firstValue("Idempotent-Replayed")).hasValue("true");

        await("Payment chi xong").atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(disbursementStatuses(insured)).containsExactly("SUCCEEDED"));

        assertThat(policyDb().queryForObject(
                        "SELECT count(*) FROM policy.claim WHERE claim_id = ?", Integer.class, claimId))
                .isEqualTo(1);
        assertThat(inpatientUsed(insured)).isEqualByComparingTo("21838000");
        Map<String, Object> disbursement = paymentDb().queryForMap(
                "SELECT idempotency_key, amount, payout_account_ref FROM payment.disbursement WHERE claim_id = ?",
                claimId);
        assertThat(disbursement)
                .containsEntry("idempotency_key", "claim:" + claimId)
                .containsEntry("payout_account_ref", insured.accountRef());
        assertThat((BigDecimal) disbursement.get("amount")).isEqualByComparingTo("21838000");
        assertCreditedExactly(insured, 1, opening.add(new BigDecimal("21838000")));
    }

    @Test
    @DisplayName("E2: còn 8 triệu hạn mức, 2 claim (15 và 6 triệu) gửi đồng thời qua 2 pod Policy → chi đúng 8 triệu")
    void shouldNeverPayMoreThanRemainingLimitUnderConcurrentApprovals() throws Exception {
        Insured insured = seedPolicy(newAccountRef(), BigDecimal.ZERO);
        useInpatientLimit(insured, "92000000");
        String claimA = claimId();
        String claimB = claimId();
        String keyA = "idem-" + UUID.randomUUID();
        String keyB = "idem-" + UUID.randomUUID();
        String bodyA = approvalBody(insured, "15000000");
        String bodyB = approvalBody(insured, "6000000");

        int requests = 20;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests)) {
            for (int i = 0; i < requests; i++) {
                boolean a = i % 2 == 0;
                URI pod = policyUrl(i / 2);
                // Mỗi claim gửi lặp 10 lần với cùng khóa, xen kẽ hai pod: client retry, Gateway retry
                futures.add(pool.submit(() -> {
                    start.await();
                    return a ? approve(pod, claimA, keyA, bodyA) : approve(pod, claimB, keyB, bodyB);
                }));
            }
            start.countDown();
            Map<String, Set<String>> decisionsByClaim = new HashMap<>();
            for (Future<HttpResponse<String>> future : futures) {
                HttpResponse<String> response = future.get(60, TimeUnit.SECONDS);
                assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
                JsonNode node = json.readTree(response.body());
                decisionsByClaim
                        .computeIfAbsent(node.get("claimId").asText(), k -> new HashSet<>())
                        .add(node.get("status").asText() + "/" + node.at("/approvedAmount/amount").asText());
            }
            assertThat(decisionsByClaim).as("mọi lần gửi lặp của một claim nhận cùng một quyết định")
                    .hasSize(2)
                    .allSatisfy((claim, decisions) -> assertThat(decisions).hasSize(1));
        }

        assertThat(inpatientUsed(insured)).isEqualByComparingTo(INPATIENT_LIMIT);
        int approvedClaims = policyDb().queryForObject(
                "SELECT count(*) FROM policy.claim WHERE policy_id = ? AND status = 'APPROVED'",
                Integer.class,
                insured.policyId());
        assertThat(approvedClaims).isBetween(1, 2);
        await("Payment chi mọi claim được duyệt").atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(disbursementStatuses(insured)).hasSize(approvedClaims).containsOnly("SUCCEEDED"));
        assertThat(paymentDb().queryForObject(
                        "SELECT sum(amount) FROM payment.disbursement WHERE policy_id = ?",
                        BigDecimal.class,
                        insured.policyId()))
                .as("tiền chi = tiền trừ hạn mức")
                .isEqualByComparingTo("8000000");
        assertCreditedExactly(insured, approvedClaims, new BigDecimal("8000000"));
    }

    @Test
    @DisplayName("Ngân hàng ghi có nhưng mất phản hồi: lệnh chi UNKNOWN, không chi lần hai; đối soát chốt SUCCEEDED")
    void shouldSettleLostCreditResponseByReconciliationWithoutSecondPayout() throws Exception {
        Insured insured = seedPolicy(lostResponseAccount, BigDecimal.ZERO);
        String claimId = claimId();

        HttpResponse<String> response = approve(policyUrl(0), claimId, "idem-" + UUID.randomUUID(),
                approvalBody(insured, "5000000"));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);

        await("đối soát chốt lệnh chi").atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(disbursementStatuses(insured)).containsExactly("SUCCEEDED"));

        UUID disbursementId = paymentDb().queryForObject(
                "SELECT id FROM payment.disbursement WHERE claim_id = ?", UUID.class, claimId);
        assertThat(disbursementHistory(disbursementId))
                .containsExactly("null>PENDING", "PENDING>PROCESSING", "PROCESSING>UNKNOWN", "UNKNOWN>SUCCEEDED");
        assertCreditedExactly(insured, 1, new BigDecimal("5000000"));
    }

    @Test
    @DisplayName("Tài khoản nhận bị khóa → chi thất bại; mở khóa rồi 10 lần chi lại qua hai pod Payment → chi đúng một lần")
    void shouldPayBlockedAccountAfterRetryFromEitherPod() throws Exception {
        BigDecimal opening = new BigDecimal("1000000.00");
        Insured insured = seedPolicy(newAccountRef(), opening);
        setAccountStatus(insured, "FROZEN");
        String claimId = claimId();
        assertThat(approve(policyUrl(0), claimId, "idem-" + UUID.randomUUID(), approvalBody(insured, "8000000"))
                        .statusCode())
                .isEqualTo(201);
        await("ngân hàng từ chối").atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(disbursementStatuses(insured)).containsExactly("FAILED"));
        UUID failedId = paymentDb().queryForObject(
                "SELECT id FROM payment.disbursement WHERE claim_id = ?", UUID.class, claimId);
        setAccountStatus(insured, "ACTIVE");

        String submitter = env.userToken("insurbank-web", "officer-e2e", "claims:submit");
        assertThat(retryPayout(0, failedId, submitter).statusCode()).as("người nộp hồ sơ không chi lại được").isEqualTo(403);

        String approver = env.userToken("insurbank-web", "reviewer-e2e", "claims:approve");
        int requests = 10;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        Set<String> payoutIds = new HashSet<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests)) {
            for (int i = 0; i < requests; i++) {
                int pod = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return retryPayout(pod, failedId, approver);
                }));
            }
            start.countDown();
            for (Future<HttpResponse<String>> future : futures) {
                HttpResponse<String> response = future.get(60, TimeUnit.SECONDS);
                // 202: pod kia vừa chèn lệnh và còn đang gọi ngân hàng
                assertThat(response.statusCode()).as(response.body()).isIn(201, 202);
                payoutIds.add(json.readTree(response.body()).get("id").asText());
            }
        }

        assertThat(payoutIds).as("mọi người bấm nhận cùng một lệnh chi, khác lệnh đã thất bại")
                .hasSize(1)
                .doesNotContain(failedId.toString());
        await("chi lại xong").atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(disbursementStatuses(insured)).containsExactly("FAILED", "SUCCEEDED"));
        assertCreditedExactly(insured, 1, opening.add(new BigDecimal("8000000")));
        assertThat(inpatientUsed(insured)).as("chi lại không trừ hạn mức thêm lần nữa").isEqualByComparingTo("8000000");
    }

    @Test
    @DisplayName("Lần vết: từ request duyệt tới lúc ngân hàng ghi có là một vết, nối vào mã vết của bên gọi (ADR-0025)")
    void shouldTraceApprovalFromCallerToBankCredit() throws Exception {
        Insured insured = seedPolicy(newAccountRef(), BigDecimal.ZERO);
        String traceId = UUID.randomUUID().toString().replace("-", "");
        String callerSpanId = traceId.substring(16);
        String claimId = claimId();

        HttpResponse<String> response = approve(policyUrl(0), claimId, "idem-" + UUID.randomUUID(),
                approvalBody(insured, "5000000"), "traceparent", "00-" + traceId + "-" + callerSpanId + "-01");
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);

        await("vết tới bước ghi có").atMost(Duration.ofSeconds(60)).untilAsserted(() -> {
            List<JaegerSpan> trace = env.jaeger().trace(traceId);
            assertThat(trace).extracting(span -> span.service() + ": " + span.name()).containsExactlyInAnyOrder(
                    "policy-service: http post /v1/claims/{claimId}/approval",
                    "policy-service: outbox ClaimApproved",
                    "payment-service: " + E2eEnvironment.CLAIM_APPROVED + " receive",
                    "payment-service: bank.credit");
            assertThat(trace).filteredOn(span -> span.name().startsWith("http post")).singleElement().satisfies(span -> {
                assertThat(span.parentId()).isEqualTo(callerSpanId);
                assertThat(span.tags()).containsEntry("status", "201").doesNotContainKey("http.url");
            });
            assertThat(trace).filteredOn(span -> span.name().equals("bank.credit")).singleElement()
                    .satisfies(span -> assertThat(span.tags()).containsEntry("outcome", "approved"));
            // Cách tìm ghi trong infra/README.md, ở cả hai service
            assertThat(env.jaeger().traceIdsWithTag("policy-service", "correlation_id", claimId)).containsExactly(traceId);
            assertThat(env.jaeger().traceIdsWithTag("payment-service", "correlation_id", claimId)).containsExactly(traceId);
        });
    }

    // ------------------------------------------------------------------ dữ liệu đầu vào

    /** Hợp đồng sức khỏe ACTIVE và tài khoản nhận tiền (cũng là tài khoản trích phí, thiết kế tuần 9 mục 4.3). */
    private record Insured(UUID policyId, String accountRef, LocalDate effectiveDate) {}

    private static String newAccountRef() {
        return "ACCTKN-E2E-" + UUID.randomUUID();
    }

    private static String claimId() {
        return "CLM-E2E-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    private Insured seedPolicy(String accountRef, BigDecimal openingBalance) {
        paymentDb().update(
                """
                INSERT INTO mock_core_bank.account (id, customer_ref, account_ref, currency, balance, status)
                VALUES (?, ?, ?, 'VND', ?, 'ACTIVE')
                """,
                UUID.randomUUID(),
                CUSTOMER,
                accountRef,
                openingBalance);
        // Ngày 1 của tháng trước: tránh hiệu lực 29/2, và ngày sự kiện (hôm qua) luôn trong năm hợp đồng đầu tiên
        LocalDate effective = LocalDate.now(BUSINESS_ZONE).minusMonths(1).withDayOfMonth(1);
        UUID policyId = UUID.randomUUID();
        policyDb().update(
                """
                INSERT INTO policy.policy (id, policy_number, product_code, customer_ref, debit_account_ref, status,
                    sum_insured, premium_amount, currency, payment_frequency, grace_period_days,
                    effective_date, expiry_date)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE', 200000000, 350000, 'VND', 'MONTHLY', 30, ?, ?)
                """,
                policyId,
                "E2E-" + policyId.toString().substring(0, 23),
                PRODUCT,
                CUSTOMER,
                accountRef,
                Date.valueOf(effective),
                Date.valueOf(effective.plusYears(1)));
        return new Insured(policyId, accountRef, effective);
    }

    /** Hạn mức nội trú năm hợp đồng đầu tiên đã dùng {@code used} (ca E2: 92 triệu). */
    private void useInpatientLimit(Insured insured, String used) {
        policyDb().update(
                """
                INSERT INTO policy.claim_limit
                    (policy_id, benefit, period_start, period_end, limit_amount, used_amount, currency)
                VALUES (?, 'INPATIENT', ?, ?, ?, ?, 'VND')
                """,
                insured.policyId(),
                Date.valueOf(insured.effectiveDate()),
                Date.valueOf(insured.effectiveDate().plusYears(1)),
                new BigDecimal(INPATIENT_LIMIT),
                new BigDecimal(used));
    }

    /** Đề xuất của AI cho ca nội trú hợp lệ: Fraud Score 0, được tự duyệt ({@code fraudScore < 30}). */
    private String approvalBody(Insured insured, String amount) throws Exception {
        return json.writeValueAsString(Map.of(
                "policyId", insured.policyId().toString(),
                "benefit", "INPATIENT",
                "eventDate", LocalDate.now(BUSINESS_ZONE).minusDays(1).toString(),
                "claimedAmount", Map.of("amount", amount, "currency", "VND"),
                "proposedAmount", Map.of("amount", amount, "currency", "VND"),
                "aiDecision", "APPROVE",
                "citedClauses", List.of("SK-4.1"),
                "fraudScore", 0,
                // Mỗi claim một hóa đơn: Policy chỉ chi một lần cho một hóa đơn (ADR-0017)
                "invoice", Map.of(
                        "sellerTaxCode", E2eAiStub.SELLER_TAX_CODE,
                        "symbol", E2eAiStub.INVOICE_SYMBOL,
                        "number", "%08d".formatted(INVOICE_NUMBERS.incrementAndGet()))));
    }

    private HttpResponse<String> approve(URI pod, String claimId, String key, String body, String... extraHeaders)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(pod.resolve("/v1/claims/" + claimId + "/approval"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (extraHeaders.length > 0) {
            request.headers(extraHeaders);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> retryPayout(int pod, UUID failedId, String userToken) throws Exception {
        List<URI> pods = env.paymentUrls();
        HttpRequest request = HttpRequest.newBuilder(
                        pods.get(pod % pods.size()).resolve("/v1/disbursements/" + failedId + "/retry"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + userToken)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void setAccountStatus(Insured insured, String status) {
        paymentDb().update(
                "UPDATE mock_core_bank.account SET status = ? WHERE account_ref = ?", status, insured.accountRef());
    }

    private URI policyUrl(int index) {
        List<URI> pods = env.policyUrls();
        return pods.get(index % pods.size());
    }

    // ------------------------------------------------------------------ kiểm tra

    private List<String> disbursementHistory(UUID disbursementId) {
        return paymentDb().queryForList(
                """
                SELECT coalesce(from_status, 'null') || '>' || to_status
                FROM payment.disbursement_status_history WHERE disbursement_id = ? ORDER BY id
                """,
                String.class,
                disbursementId);
    }

    private BigDecimal inpatientUsed(Insured insured) {
        return policyDb().queryForObject(
                "SELECT used_amount FROM policy.claim_limit WHERE policy_id = ? AND benefit = 'INPATIENT'",
                BigDecimal.class,
                insured.policyId());
    }

    private PayoutChecks payouts() {
        return new PayoutChecks(env.paymentDb());
    }

    private List<String> disbursementStatuses(Insured insured) {
        return payouts().disbursementStatuses(insured.policyId());
    }

    private void assertCreditedExactly(Insured insured, int credits, BigDecimal expectedBalance) {
        payouts().assertCreditedExactly(insured.accountRef(), credits, expectedBalance);
    }

    private JdbcTemplate policyDb() {
        return env.policyDb();
    }

    private JdbcTemplate paymentDb() {
        return env.paymentDb();
    }
}
