package com.insurbank.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageOutputStream;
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
 * Hồ sơ bồi thường nộp qua web chạy từ đầu đến cuối (thiết kế Tuần 10, PR 10c), qua tiến trình thật của Policy và
 * Payment, AI là {@link E2eAiStub}:
 *
 * <pre>
 * POST /v1/claims (ảnh PNG, token người nhập) ─▶ Policy ─▶ AI: POST /v1/ocr/invoices
 * ClaimSubmissionJob (mọi pod): GET job OCR ─▶ Payment: đặc trưng hành vi (token của Policy) ─▶ AI: assess
 *        ─▶ tự duyệt (lõi 9a, trừ hạn mức, outbox ClaimApproved) hoặc AWAITING_REVIEW ─▶ người duyệt
 *        ─relay─▶ insurbank.claim.approved.v1 ─▶ Payment: disbursement ─▶ ngân hàng giả lập ghi có
 * </pre>
 *
 * <p>Test đóng vai trang web sau Gateway: token người dùng của client {@code insurbank-web} (như {@code TokenRelay}).
 * Đặc trưng hành vi do Payment thật tính từ sổ cái ngân hàng giả lập mà test nạp, nên con số stub AI nhận được là bằng
 * chứng dữ liệu đi đúng đường Payment → Policy → AI.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Hồ sơ nộp qua web end-to-end: ảnh → AI (giả) → Policy quyết định → Kafka → Payment chi")
class ClaimSubmissionEndToEndIT {

    private static final AtomicInteger INVOICE_NUMBERS = new AtomicInteger(60_000_000);
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final String PRODUCT = "HEALTH_GOLD_E2E";
    private static final String CUSTOMER = "CUS-E2E";
    private static final String WEB_CLIENT = "insurbank-web";
    private static final String OFFICER = "e2e-officer";
    private static final String REVIEWER = "e2e-reviewer";
    private static final Duration DECISION_TIMEOUT = Duration.ofSeconds(60);

    private final E2eEnvironment env = new E2eEnvironment();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final ObjectMapper json = new ObjectMapper();
    private String officerToken;
    private String reviewerToken;

    @RegisterExtension
    final TestWatcher dumpServiceLogsOnFailure = new TestWatcher() {
        @Override
        public void testFailed(ExtensionContext context, Throwable cause) {
            env.services().forEach(service -> System.err.println(service.tail(60)));
        }
    };

    @BeforeAll
    void startEnvironment() throws Exception {
        env.start("ACCTKN-E2E-LOST-" + UUID.randomUUID());
        officerToken = env.userToken(WEB_CLIENT, OFFICER, "claims:submit");
        reviewerToken = env.userToken(WEB_CLIENT, REVIEWER, "claims:approve");
        // Sản phẩm phải có bộ điều khoản (rules_version, V6) thì mới nộp được hồ sơ; hạn mức nội trú như HEALTH_GOLD
        policyDb().update("""
                INSERT INTO policy.product (code, name, line_of_business, rules_version)
                VALUES (?, 'E2E', 'HEALTH', ?)
                """, PRODUCT, E2eAiStub.RULES_VERSION);
        policyDb().update("""
                INSERT INTO policy.product_benefit_limit (product_code, benefit, limit_basis, annual_limit, currency)
                VALUES (?, 'INPATIENT', 'FIXED', 100000000, 'VND')
                """, PRODUCT);
    }

    @AfterAll
    void stopEnvironment() {
        env.close();
    }

    @AfterEach
    void noMessageEndedInDeadLetterTopic() throws Exception {
        assertThat(env.deadLetterCount()).as("số message vào DLT").isZero();
        assertThat(env.aiStub().callers()).as("token gọi AI: luôn của chính Policy")
                .isSubsetOf(E2eEnvironment.POLICY_CLIENT);
    }

    @Test
    @DisplayName("H1: nộp 6 lần song song cùng khóa qua 2 pod → 1 hồ sơ; Payment cho đặc trưng sạch → tự duyệt → chi đúng một lần")
    void shouldAutoApproveCleanClaimAndPayItExactlyOnce() throws Exception {
        LocalDate eventDate = today().minusDays(1);
        LocalDate openedOn = eventDate.minusYears(7);
        Insured insured = seedSalariedInsured(eventDate, openedOn);
        byte[] image = syntheticInvoice("H1");
        String key = "idem-" + UUID.randomUUID();

        // Người nhập bấm gửi nhiều lần, Gateway gửi lại sang pod khác: cùng khóa, cùng ảnh, cùng trường
        List<HttpResponse<String>> responses = submitConcurrently(6, key, insured, eventDate, image);

        assertThat(responses).allSatisfy(r -> assertThat(r.statusCode()).as(r.body()).isEqualTo(202));
        assertThat(responses.stream().map(this::claimIdOf).distinct().toList()).as("một hồ sơ cho một khóa").hasSize(1);
        assertThat(responses.stream().filter(r -> r.headers().firstValue("Idempotent-Replayed").orElse("").equals("false")))
                .as("đúng một lần nộp tạo hồ sơ, các lần khác nhận lại hồ sơ đó")
                .hasSize(1);
        String claimId = claimIdOf(responses.get(0));
        HttpResponse<String> reused = submit(policyUrl(0), key, insured, eventDate.minusDays(1), image);
        assertThat(reused.statusCode()).as("cùng khóa, khác nội dung").isEqualTo(422);
        assertThat(json.readTree(reused.body()).path("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

        JsonNode submission = awaitStatus(claimId, "APPROVED");

        assertThat(submission.path("behaviorStatus").asText()).isEqualTo("PROVIDED");
        assertThat(submission.at("/assessment/fraudScore").asInt()).isZero();
        assertThat(submission.at("/decision/approvedBy").asText()).isEqualTo("system:auto");
        assertThat(new BigDecimal(submission.at("/decision/approvedAmount/amount").asText()))
                .isEqualByComparingTo("21838000");
        assertThat(submission.path("reviewedBy").asText()).as("kênh tự duyệt, không có người").isEqualTo("system:auto");
        assertThat(count("SELECT count(*) FROM policy.claim_submission WHERE policy_id = ?", insured))
                .as("hồ sơ trong DB").isEqualTo(1);
        assertThat(count("SELECT count(*) FROM policy.claim WHERE policy_id = ?", insured))
                .as("dòng quyết định tiền").isEqualTo(1);
        assertAiSawOneImageAndOneAssessment(claimId, image, new Behavior(daysBetween(openedOn, eventDate), 3, false));

        await("Payment chi xong").atMost(DECISION_TIMEOUT).untilAsserted(() ->
                assertThat(payouts().disbursementStatuses(insured.policyId())).containsExactly("SUCCEEDED"));
        assertThat(paymentDb().queryForObject(
                        "SELECT idempotency_key FROM payment.disbursement WHERE claim_id = ?", String.class, claimId))
                .isEqualTo("claim:" + claimId);
        assertThat(inpatientUsed(insured)).isEqualByComparingTo("21838000");
        payouts().assertCreditedExactly(insured.accountRef(), 1, new BigDecimal("22838000"));
    }

    @Test
    @DisplayName("H5: tài khoản mới, không lương, tiền cá nhân vào trước kỳ phí → AI nhận đúng đặc trưng → người duyệt → chi đúng một lần")
    void shouldRouteBehaviourAnomalyToReviewerAndPayOnceAfterApproval() throws Exception {
        LocalDate eventDate = today().minusDays(1);
        LocalDate openedOn = eventDate.minusDays(40);
        LocalDate premiumDay = eventDate.minusDays(33);
        Insured insured = seedInsured(openedOn, premiumDay, "34800000", "ANNUAL");
        // Sổ cái như ca H5 trong mock-data: 2 cá nhân chuyển tiền vào, 2 ngày sau đóng phí năm, rồi phí dịch vụ
        book(insured, eventDate.minusDays(35), 'C', "15000000", "15000000", "TRANSFER_IN");
        book(insured, eventDate.minusDays(35), 'C', "20000000", "35000000", "TRANSFER_IN");
        book(insured, premiumDay, 'D', "34800000", "200000", "PREMIUM");
        book(insured, eventDate.minusDays(21), 'D', "150000", "50000", "FEE");
        setBalance(insured, "50000");
        byte[] image = syntheticInvoice("H5");

        HttpResponse<String> submitted = submit(policyUrl(0), "idem-" + UUID.randomUUID(), insured, eventDate, image);
        assertThat(submitted.statusCode()).as(submitted.body()).isEqualTo(202);
        String claimId = claimIdOf(submitted);

        JsonNode submission = awaitStatus(claimId, "AWAITING_REVIEW");

        assertThat(submission.path("behaviorStatus").asText()).isEqualTo("PROVIDED");
        assertThat(submission.at("/assessment/decision").asText()).isEqualTo("MANUAL_REVIEW");
        assertThat(submission.at("/assessment/fraudScore").asInt()).isEqualTo(50);
        assertThat(submission.at("/assessment/approvedAmount").isNull()).as("AI giữ lại số đề xuất").isTrue();
        assertThat(submission.path("decision").isNull()).as("chưa có quyết định tiền").isTrue();
        assertAiSawOneImageAndOneAssessment(claimId, image, new Behavior(40, 0, true));
        assertThat(count("SELECT count(*) FROM policy.claim WHERE policy_id = ?", insured)).isZero();

        // Người duyệt không được ai báo mã: tìm thấy hồ sơ trong hàng chờ, ở pod khác pod đã nhận hồ sơ
        JsonNode waiting = newestWaitingClaimOf(OFFICER);
        assertThat(waiting.path("claimId").asText()).isEqualTo(claimId);
        assertThat(waiting.at("/assessment/fraudScore").asInt()).isEqualTo(50);
        assertThat(waiting.at("/assessment/approvedAmount").isNull()).isTrue();
        assertThat(reviewQueue(officerToken).statusCode()).as("người nộp không xem được hàng chờ").isEqualTo(403);
        String found = waiting.path("claimId").asText();

        // AI không đề xuất số thì Java không tự nghĩ ra số: người duyệt phải nhập
        HttpResponse<String> withoutAmount = review(policyUrl(1), found, "idem-" + UUID.randomUUID(), null);
        assertThat(withoutAmount.statusCode()).as(withoutAmount.body()).isEqualTo(422);
        assertThat(json.readTree(withoutAmount.body()).path("code").asText()).isEqualTo("CLAIM_AMOUNT_REQUIRED");

        String reviewKey = "idem-" + UUID.randomUUID();
        HttpResponse<String> approved = review(policyUrl(0), found, reviewKey, "55200000");
        HttpResponse<String> retried = review(policyUrl(1), found, reviewKey, "55200000");

        assertThat(approved.statusCode()).as(approved.body()).isEqualTo(200);
        JsonNode decided = json.readTree(approved.body());
        assertThat(decided.path("status").asText()).isEqualTo("APPROVED");
        assertThat(decided.path("reviewedBy").asText()).isEqualTo(REVIEWER);
        assertThat(decided.at("/decision/approvedBy").asText()).isEqualTo(REVIEWER);
        assertThat(new BigDecimal(decided.at("/decision/approvedAmount/amount").asText())).isEqualByComparingTo("55200000");
        assertThat(retried.statusCode()).as("người duyệt bấm lại, sang pod khác").isEqualTo(200);
        assertThat(retried.headers().firstValue("Idempotent-Replayed")).hasValue("true");
        assertThat(waitingClaims()).as("đã quyết định thì rời hàng chờ")
                .noneMatch(item -> claimId.equals(item.path("claimId").asText()));

        await("Payment chi xong").atMost(DECISION_TIMEOUT).untilAsserted(() ->
                assertThat(payouts().disbursementStatuses(insured.policyId())).containsExactly("SUCCEEDED"));
        assertThat(count("SELECT count(*) FROM policy.claim WHERE policy_id = ?", insured)).isEqualTo(1);
        assertThat(inpatientUsed(insured)).isEqualByComparingTo("55200000");
        payouts().assertCreditedExactly(insured.accountRef(), 1, new BigDecimal("55250000"));
    }

    @Test
    @DisplayName("Hóa đơn H1 đã chi, nộp lại bằng ảnh khác → chờ duyệt → duyệt bị 422 → ngân hàng ghi có đúng một lần")
    void shouldBlockResubmittedInvoiceAfterPayoutAndCreditOnce() throws Exception {
        LocalDate eventDate = today().minusDays(1);
        Insured insured = seedSalariedInsured(eventDate, eventDate.minusYears(7));
        String invoiceNo = nextInvoiceNo();
        String paid = submitted(submit(
                policyUrl(0), "idem-" + UUID.randomUUID(), insured, eventDate, syntheticInvoice("H1", invoiceNo)));
        awaitStatus(paid, "APPROVED");
        await("Payment chi xong").atMost(DECISION_TIMEOUT).untilAsserted(() ->
                assertThat(payouts().disbursementStatuses(insured.policyId())).containsExactly("SUCCEEDED"));

        // Quét lại tờ hóa đơn: byte ảnh khác nên AI tạo job OCR mới, chỉ định danh hóa đơn là giống
        String again = submitted(submit(
                policyUrl(1), "idem-" + UUID.randomUUID(), insured, eventDate, syntheticInvoice("H1", invoiceNo)));
        JsonNode held = awaitStatus(again, "AWAITING_REVIEW");

        assertThat(again).isNotEqualTo(paid);
        assertThat(held.at("/invoice/check").asText()).isEqualTo("VERIFIED");
        assertThat(held.at("/invoice/duplicateOfClaimId").asText()).isEqualTo(paid);
        assertThat(held.at("/assessment/fraudScore").asInt()).as("AI chấm DUP_INVOICE").isEqualTo(50);
        assertThat(env.aiStub().assessCalls(again)).as("Policy báo claim trùng cho AI").isNotEmpty().allSatisfy(call ->
                assertThat(call.body().at("/history/duplicateOfClaimId").asText()).isEqualTo(paid));

        HttpResponse<String> approval = review(policyUrl(0), again, "idem-" + UUID.randomUUID(), "21838000");

        assertThat(approval.statusCode()).as(approval.body()).isEqualTo(422);
        assertThat(json.readTree(approval.body()).path("code").asText()).isEqualTo("DUPLICATE_INVOICE");
        assertThat(count("SELECT count(*) FROM policy.claim WHERE policy_id = ?", insured)).isEqualTo(1);
        assertThat(inpatientUsed(insured)).isEqualByComparingTo("21838000");
        assertThat(payouts().disbursementStatuses(insured.policyId())).containsExactly("SUCCEEDED");
        payouts().assertCreditedExactly(insured.accountRef(), 1, new BigDecimal("22838000"));
    }

    @Test
    @DisplayName("Hai hợp đồng nộp cùng một hóa đơn qua hai pod → đúng một lần ghi có")
    void shouldPayOneInvoiceOnceAcrossTwoPoliciesAndPods() throws Exception {
        LocalDate eventDate = today().minusDays(1);
        Insured first = seedSalariedInsured(eventDate, eventDate.minusYears(7));
        Insured second = seedSalariedInsured(eventDate, eventDate.minusYears(7));
        String invoiceNo = nextInvoiceNo();
        CountDownLatch start = new CountDownLatch(1);
        String firstClaim;
        String secondClaim;
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<HttpResponse<String>> viaPod0 = pool.submit(() -> {
                start.await();
                return submit(policyUrl(0), "idem-" + UUID.randomUUID(), first, eventDate,
                        syntheticInvoice("H1", invoiceNo));
            });
            Future<HttpResponse<String>> viaPod1 = pool.submit(() -> {
                start.await();
                return submit(policyUrl(1), "idem-" + UUID.randomUUID(), second, eventDate,
                        syntheticInvoice("H1", invoiceNo));
            });
            start.countDown();
            firstClaim = submitted(viaPod0.get(60, TimeUnit.SECONDS));
            secondClaim = submitted(viaPod1.get(60, TimeUnit.SECONDS));
        }

        String firstStatus = awaitStatus(firstClaim, "APPROVED", "AWAITING_REVIEW").path("status").asText();
        String secondStatus = awaitStatus(secondClaim, "APPROVED", "AWAITING_REVIEW").path("status").asText();

        assertThat(List.of(firstStatus, secondStatus)).as("một hóa đơn, một claim được chi")
                .containsExactlyInAnyOrder("APPROVED", "AWAITING_REVIEW");
        boolean firstWon = firstStatus.equals("APPROVED");
        Insured winner = firstWon ? first : second;
        Insured loser = firstWon ? second : first;
        JsonNode held = awaitStatus(firstWon ? secondClaim : firstClaim, "AWAITING_REVIEW");
        assertThat(held.at("/invoice/duplicateOfClaimId").asText()).isEqualTo(firstWon ? firstClaim : secondClaim);

        await("Payment chi xong").atMost(DECISION_TIMEOUT).untilAsserted(() ->
                assertThat(payouts().disbursementStatuses(winner.policyId())).containsExactly("SUCCEEDED"));
        payouts().assertCreditedExactly(winner.accountRef(), 1, new BigDecimal("22838000"));
        assertThat(count("SELECT count(*) FROM policy.claim WHERE policy_id = ?", loser)).isZero();
        assertThat(payouts().disbursementStatuses(loser.policyId())).isEmpty();
        payouts().assertCreditedExactly(loser.accountRef(), 0, new BigDecimal("1000000"));
    }

    // ------------------------------------------------------------------ dữ liệu đầu vào

    /** Hợp đồng sức khỏe ACTIVE và tài khoản ngân hàng (trích phí, nhận tiền bồi thường, nguồn đặc trưng hành vi). */
    private record Insured(UUID policyId, UUID accountId, String accountRef) {}

    /** Đặc trưng hành vi Payment tính từ sổ cái; AI phải nhận đúng như vậy. */
    private record Behavior(int accountAgeDays, int salaryCredits3m, boolean thirdPartyCreditBeforePremium) {}

    private static LocalDate today() {
        return LocalDate.now(BUSINESS_ZONE);
    }

    private static int daysBetween(LocalDate from, LocalDate to) {
        return (int) ChronoUnit.DAYS.between(from, to);
    }

    private Insured seedInsured(LocalDate openedOn, LocalDate effective, String premium, String frequency) {
        String accountRef = "ACCTKN-E2E-" + UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        paymentDb().update(
                """
                INSERT INTO mock_core_bank.account (id, customer_ref, account_ref, currency, balance, status, opened_on)
                VALUES (?, ?, ?, 'VND', 1000000, 'ACTIVE', ?)
                """,
                accountId, CUSTOMER, accountRef, Date.valueOf(openedOn));
        UUID policyId = UUID.randomUUID();
        policyDb().update(
                """
                INSERT INTO policy.policy (id, policy_number, product_code, customer_ref, debit_account_ref, status,
                    sum_insured, premium_amount, currency, payment_frequency, grace_period_days,
                    effective_date, expiry_date)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE', 1000000000, ?, 'VND', ?, 30, ?, ?)
                """,
                policyId,
                "E2E-" + policyId.toString().substring(0, 23),
                PRODUCT,
                CUSTOMER,
                accountRef,
                new BigDecimal(premium),
                frequency,
                Date.valueOf(effective),
                Date.valueOf(effective.plusYears(1)));
        return new Insured(policyId, accountId, accountRef);
    }

    /** Tài khoản lương lâu năm: 3 kỳ lương, phí tự trích, không có tiền cá nhân chuyển vào → hành vi sạch. Số dư 1 triệu. */
    private Insured seedSalariedInsured(LocalDate eventDate, LocalDate openedOn) {
        Insured insured = seedInsured(openedOn, eventDate.minusMonths(6), "500000", "MONTHLY");
        book(insured, eventDate.minusDays(75), 'C', "32000000", "32000000", "SALARY");
        book(insured, eventDate.minusDays(70), 'D', "500000", "31500000", "PREMIUM");
        book(insured, eventDate.minusDays(45), 'C', "32000000", "63500000", "SALARY");
        book(insured, eventDate.minusDays(40), 'D', "500000", "63000000", "PREMIUM");
        book(insured, eventDate.minusDays(15), 'C', "32000000", "95000000", "SALARY");
        book(insured, eventDate.minusDays(10), 'D', "500000", "94500000", "PREMIUM");
        book(insured, eventDate.minusDays(5), 'D', "93500000", "1000000", "TRAVEL");
        return insured;
    }

    /** Một bút toán sổ cái lúc 10:00 giờ Việt Nam: Payment tính đặc trưng theo ngày nghiệp vụ. */
    private void book(Insured insured, LocalDate day, char direction, String amount, String balanceAfter,
            String category) {
        OffsetDateTime bookedAt = day.atTime(LocalTime.of(10, 0)).atZone(BUSINESS_ZONE).toOffsetDateTime();
        paymentDb().update(
                """
                INSERT INTO mock_core_bank.ledger_entry
                    (account_id, direction, amount, balance_after, category, merchant_name, booked_at)
                VALUES (?, ?, ?, ?, ?, 'E2E', ?)
                """,
                insured.accountId(), String.valueOf(direction), new BigDecimal(amount), new BigDecimal(balanceAfter),
                category, bookedAt);
    }

    private void setBalance(Insured insured, String balance) {
        paymentDb().update("UPDATE mock_core_bank.account SET balance = ? WHERE id = ?",
                new BigDecimal(balance), insured.accountId());
    }

    /**
     * Ảnh hóa đơn PNG mang đúng hai nhãn mà bộ sinh dữ liệu ghi lên ảnh vàng: {@code data_class=SYNTHETIC} (ADR-0016)
     * và {@code doc_id=golden-<ca>}. Ảnh vàng thật không nằm trong git (sinh lại từ seed, ADR-0015), và stub AI chỉ
     * đọc nhãn, không đọc điểm ảnh, nên test tự tạo ảnh. Không vẽ chữ: CI Linux headless có thể thiếu font.
     *
     * <p>Hai nhãn chỉ có trong test: {@code invoice_no} là số hóa đơn stub "đọc được"; {@code scan_id} ngẫu nhiên làm mỗi
     * lần gọi ra byte khác nhau, như quét lại cùng một tờ giấy.
     */
    private static byte[] syntheticInvoice(String caseId, String invoiceNo) throws IOException {
        BufferedImage image = new BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, image.getWidth(), image.getHeight());
        g.dispose();
        ImageWriter writer = ImageIO.getImageWritersByFormatName("png").next();
        try {
            IIOMetadata metadata =
                    writer.getDefaultImageMetadata(ImageTypeSpecifier.createFromRenderedImage(image), null);
            IIOMetadataNode text = new IIOMetadataNode("tEXt");
            text.appendChild(textEntry("data_class", "SYNTHETIC"));
            text.appendChild(textEntry("doc_id", "golden-" + caseId));
            text.appendChild(textEntry("invoice_no", invoiceNo));
            text.appendChild(textEntry("scan_id", UUID.randomUUID().toString()));
            IIOMetadataNode root = new IIOMetadataNode("javax_imageio_png_1.0");
            root.appendChild(text);
            metadata.mergeTree("javax_imageio_png_1.0", root);
            ByteArrayOutputStream png = new ByteArrayOutputStream();
            try (ImageOutputStream out = ImageIO.createImageOutputStream(png)) {
                writer.setOutput(out);
                writer.write(new IIOImage(image, null, metadata));
            }
            return png.toByteArray();
        } finally {
            writer.dispose();
        }
    }

    /** Ảnh của một hóa đơn chưa hồ sơ nào dùng. */
    private static byte[] syntheticInvoice(String caseId) throws IOException {
        return syntheticInvoice(caseId, nextInvoiceNo());
    }

    private static String nextInvoiceNo() {
        return "%08d".formatted(INVOICE_NUMBERS.incrementAndGet());
    }

    private static IIOMetadataNode textEntry(String keyword, String value) {
        IIOMetadataNode entry = new IIOMetadataNode("tEXtEntry");
        entry.setAttribute("keyword", keyword);
        entry.setAttribute("value", value);
        return entry;
    }

    // ------------------------------------------------------------------ gọi API như trang web

    private List<HttpResponse<String>> submitConcurrently(
            int requests, String key, Insured insured, LocalDate eventDate, byte[] image) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<HttpResponse<String>>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(requests)) {
            for (int i = 0; i < requests; i++) {
                URI pod = policyUrl(i);
                futures.add(pool.submit(() -> {
                    start.await();
                    return submit(pod, key, insured, eventDate, image);
                }));
            }
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(60, TimeUnit.SECONDS));
            }
            return responses;
        }
    }

    private HttpResponse<String> submit(URI pod, String key, Insured insured, LocalDate eventDate, byte[] image)
            throws Exception {
        String boundary = "e2e-" + UUID.randomUUID();
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("policyId", insured.policyId().toString());
        fields.put("benefit", "INPATIENT");
        fields.put("eventDate", eventDate.toString());
        HttpRequest request = HttpRequest.newBuilder(pod.resolve("/v1/claims"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + officerToken)
                .header("Idempotency-Key", key)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipart(boundary, fields, image)))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static byte[] multipart(String boundary, Map<String, String> fields, byte[] image) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        fields.forEach((name, value) -> body.writeBytes(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n")
                .getBytes(StandardCharsets.UTF_8)));
        body.writeBytes(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"image\"; filename=\"invoice.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.writeBytes(image);
        body.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return body.toByteArray();
    }

    private HttpResponse<String> review(URI pod, String claimId, String key, String amount) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", "APPROVE");
        if (amount != null) {
            body.put("approvedAmount", Map.of("amount", amount, "currency", "VND"));
        }
        body.put("note", "Đã đối chiếu hồ sơ bệnh án (e2e)");
        HttpRequest request = HttpRequest.newBuilder(pod.resolve("/v1/claims/" + claimId + "/review"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + reviewerToken)
                .header("Idempotency-Key", key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> reviewQueue(String token) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(policyUrl(1).resolve("/v1/claims?status=AWAITING_REVIEW"))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token)
                .GET()
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private List<JsonNode> waitingClaims() throws Exception {
        HttpResponse<String> response = reviewQueue(reviewerToken);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        List<JsonNode> items = new ArrayList<>();
        json.readTree(response.body()).required("items").forEach(items::add);
        return items;
    }

    /** Test khác trong lớp cũng để lại hồ sơ chờ duyệt, nên lấy hồ sơ nộp sau cùng của người này. */
    private JsonNode newestWaitingClaimOf(String submitter) throws Exception {
        return waitingClaims().stream()
                .filter(item -> submitter.equals(item.path("submittedBy").asText()))
                .max(Comparator.comparing(item -> Instant.parse(item.path("createdAt").asText())))
                .orElseThrow();
    }

    /** Hỏi lại như trang web tới khi hồ sơ tới một trong các trạng thái mong đợi; 5xx thoáng qua thì hỏi tiếp. */
    private JsonNode awaitStatus(String claimId, String... statuses) {
        JsonNode[] last = new JsonNode[1];
        await("hồ sơ " + claimId + " → " + String.join("/", statuses)).atMost(DECISION_TIMEOUT).pollInterval(Duration.ofMillis(500))
                .untilAsserted(() -> {
                    HttpRequest request = HttpRequest.newBuilder(policyUrl(1).resolve("/v1/claims/" + claimId))
                            .timeout(Duration.ofSeconds(10))
                            .header("Authorization", "Bearer " + officerToken)
                            .GET()
                            .build();
                    HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                    last[0] = json.readTree(response.body());
                    assertThat(last[0].path("status").asText()).as(response.body()).isIn((Object[]) statuses);
                });
        return last[0];
    }

    private String submitted(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        return claimIdOf(response);
    }

    private String claimIdOf(HttpResponse<String> response) {
        try {
            return json.readTree(response.body()).path("claimId").asText();
        } catch (Exception e) {
            throw new IllegalStateException(response.body(), e);
        }
    }

    private URI policyUrl(int index) {
        List<URI> pods = env.policyUrls();
        return pods.get(index % pods.size());
    }

    // ------------------------------------------------------------------ kiểm tra

    /**
     * Phía AI: đúng ảnh đã nộp (SHA-256 khớp, một job OCR dù nộp nhiều lần), thẩm định đúng một lần, kèm
     * {@code X-Correlation-Id} = mã hồ sơ, khóa idempotency theo hồ sơ, và đặc trưng hành vi đúng như Payment tính.
     */
    private void assertAiSawOneImageAndOneAssessment(String claimId, byte[] image, Behavior expected) {
        String sha256 = E2eAiStub.sha256(image);
        List<E2eAiStub.OcrUpload> uploads = env.aiStub().uploads().stream()
                .filter(u -> u.imageSha256().equals(sha256))
                .toList();
        assertThat(uploads).as("ảnh tới AI nguyên vẹn").isNotEmpty()
                .allSatisfy(u -> assertThat(u.invoiceType()).isEqualTo("HOSPITAL"));
        UUID ocrJobId = policyDb().queryForObject(
                "SELECT ocr_job_id FROM policy.claim_submission WHERE claim_id = ?", UUID.class, claimId);
        assertThat(uploads).extracting(E2eAiStub.OcrUpload::jobId).as("một job OCR cho một ảnh").containsOnly(ocrJobId);

        List<E2eAiStub.AssessCall> calls = env.aiStub().assessCalls(claimId);
        assertThat(calls.stream().filter(c -> c.status() == 201 && !c.replayed()))
                .as("thẩm định đúng một lần dù 2 pod cùng chạy job").hasSize(1);
        assertThat(calls).allSatisfy(call -> {
            assertThat(call.status()).as(call.body().toString()).isIn(201, 409);
            assertThat(call.correlationId()).isEqualTo(claimId);
            assertThat(call.idempotencyKey()).matches("claim:" + claimId + ":assess:[0-9a-f]{16}");
            assertThat(call.body().path("productVersion").asText()).isEqualTo(E2eAiStub.RULES_VERSION);
            assertThat(call.body().path("ocrJobId").asText()).isEqualTo(ocrJobId.toString());
            JsonNode behavior = call.body().at("/history/behavior");
            assertThat(new Behavior(behavior.path("accountAgeDays").asInt(-1), behavior.path("salaryCredits3m").asInt(-1),
                            behavior.path("thirdPartyCreditBeforePremium").asBoolean()))
                    .as("đặc trưng hành vi Payment tính, Policy chuyển cho AI: " + behavior)
                    .isEqualTo(expected);
        });
    }

    private int count(String sql, Insured insured) {
        return policyDb().queryForObject(sql, Integer.class, insured.policyId());
    }

    private BigDecimal inpatientUsed(Insured insured) {
        return policyDb().queryForObject(
                "SELECT used_amount FROM policy.claim_limit WHERE policy_id = ? AND benefit = 'INPATIENT'",
                BigDecimal.class,
                insured.policyId());
    }

    private PayoutChecks payouts() {
        return new PayoutChecks(paymentDb());
    }

    private JdbcTemplate policyDb() {
        return env.policyDb();
    }

    private JdbcTemplate paymentDb() {
        return env.paymentDb();
    }
}
