package com.insurbank.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.insurbank.e2e.E2eJaeger.JaegerSpan;
import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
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
 * Luồng thu phí tự động chạy thật từ đầu đến cuối, qua tiến trình thật của cả hai service:
 *
 * <pre>
 * policy.premium_schedule ─DuePremiumJob─▶ outbox ─relay─▶ premium-due.v1 ─▶ Payment ─▶ ngân hàng giả lập
 *        ▲                                                                          │
 *        └──── PaymentResultConsumer ◀── payment.succeeded / failed.v1 ◀── relay ◀── outbox
 * </pre>
 *
 * <p>Test chỉ chạm vào hệ thống như vận hành làm: ghi dữ liệu đầu vào vào DB (thay cho phát hành hợp đồng, chưa có
 * API), rồi đọc kết quả ở cả ba nơi (Policy, Payment, ngân hàng). Mỗi test dùng hợp đồng và tài khoản riêng, nên các
 * test chạy chung một môi trường mà không ảnh hưởng nhau.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Thu phí end-to-end: Policy → Kafka → Payment → ngân hàng → Kafka → Policy")
class PremiumCollectionEndToEndIT {

    private static final BigDecimal PREMIUM = new BigDecimal("350000.00");
    private static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    private static final String PRODUCT = "HEALTH_E2E";
    private static final String CUSTOMER = "CUS-E2E";

    /** Ngân hàng giả lập trừ tiền tài khoản này rồi mới "mất phản hồi" ({@code insurbank.mock-bank.*}). */
    private final String lostResponseAccount = "ACCTKN-E2E-LOST-" + UUID.randomUUID();

    private final E2eEnvironment env = new E2eEnvironment();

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
        policyDb().update("""
                INSERT INTO policy.product (code, name, line_of_business) VALUES (?, 'E2E', 'HEALTH')
                ON CONFLICT (code) DO NOTHING
                """, PRODUCT);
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
    @DisplayName("20 kỳ đến hạn, 2 pod mỗi service: mọi kỳ PAID, mỗi tài khoản bị trừ đúng một lần")
    void shouldCollectEveryDueInstallmentExactlyOnce() {
        BigDecimal opening = new BigDecimal("5000000.00");
        List<Installment> due = IntStream.range(0, 20)
                .mapToObj(i -> seedDueInstallment(newAccountRef(), opening))
                .toList();

        await("mọi kỳ PAID").atMost(Duration.ofSeconds(90)).untilAsserted(() ->
                assertThat(due).allSatisfy(i -> assertThat(scheduleStatus(i)).isEqualTo("PAID")));

        assertThat(due).allSatisfy(i -> {
            assertThat(collectAttempts(i)).isEqualTo(1);
            assertThat(payments(i)).extracting(p -> p.get("status")).containsExactly("SUCCEEDED");
            assertThat(premiumDueEvents(i)).as("PremiumDue phát cho kỳ").isEqualTo(1);
            assertThat(policyStatus(i)).isEqualTo("ACTIVE");
            assertPaidExactlyOnce(i, opening);
        });
    }

    @Test
    @DisplayName("Thiếu số dư: kỳ OVERDUE, hợp đồng GRACE; nạp tiền → job tự thu lại → kỳ PAID, hợp đồng ACTIVE")
    void shouldRecollectAfterInsufficientFundsAndReactivatePolicy() {
        Installment installment = seedDueInstallment(newAccountRef(), BigDecimal.ZERO);

        await("hợp đồng vào ân hạn").atMost(Duration.ofSeconds(60)).untilAsserted(() ->
                assertThat(policyStatus(installment)).isEqualTo("GRACE"));
        assertThat(payments(installment).getFirst())
                .containsEntry("status", "FAILED")
                .containsEntry("failure_code", "INSUFFICIENT_FUNDS");

        BigDecimal topUp = new BigDecimal("1000000.00");
        topUp(installment, topUp);

        await("thu lại thành công").atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
            assertThat(scheduleStatus(installment)).isEqualTo("PAID");
            assertThat(policyStatus(installment)).isEqualTo("ACTIVE");
        });

        int attempts = collectAttempts(installment);
        assertThat(attempts).as("số lần thu").isBetween(2, 5);
        // Mỗi lần thu là một PremiumDue và một payment mới (idempotency key autodebit:{kỳ}:{lần thu});
        // chỉ lần cuối thành công
        assertThat(premiumDueEvents(installment)).isEqualTo(attempts);
        List<Map<String, Object>> payments = payments(installment);
        assertThat(payments).hasSize(attempts);
        assertThat(payments.subList(0, attempts - 1)).allSatisfy(p -> assertThat(p)
                .containsEntry("status", "FAILED")
                .containsEntry("failure_code", "INSUFFICIENT_FUNDS"));
        assertThat(payments.getLast()).containsEntry("status", "SUCCEEDED");
        assertPaidExactlyOnce(installment, topUp);
        assertThat(policyHistory(installment)).containsExactly("ACTIVE>GRACE", "GRACE>ACTIVE");
    }

    @Test
    @DisplayName("Ngân hàng trừ tiền nhưng mất phản hồi: payment UNKNOWN, không thu lần hai; đối soát chốt → kỳ PAID")
    void shouldSettleLostBankResponseByReconciliationWithoutSecondDebit() {
        BigDecimal opening = new BigDecimal("1000000.00");
        Installment installment = seedDueInstallment(lostResponseAccount, opening);

        await("đối soát chốt SUCCEEDED, Policy nhận PaymentSucceeded").atMost(Duration.ofSeconds(90))
                .untilAsserted(() -> assertThat(scheduleStatus(installment)).isEqualTo("PAID"));

        List<Map<String, Object>> payments = payments(installment);
        assertThat(payments).as("UNKNOWN chặn payment thứ hai cho cùng kỳ").hasSize(1);
        assertThat(paymentHistory((UUID) payments.getFirst().get("id")))
                .containsExactly("null>PENDING", "PENDING>PROCESSING", "PROCESSING>UNKNOWN", "UNKNOWN>SUCCEEDED");
        assertThat(collectAttempts(installment)).as("Policy không phát PremiumDue lần hai").isEqualTo(1);
        assertPaidExactlyOnce(installment, opening);
        assertThat(policyHistory(installment)).as("hợp đồng không vào ân hạn").isEmpty();
    }

    // ------------------------------------------------------------------ lần vết (ADR-0025)

    @Test
    @DisplayName("Một kỳ phí là một vết duy nhất, từ lúc Policy phát tới lúc Policy ghi nhận đã thu, không đứt đoạn nào")
    void shouldShowOneInstallmentAsOneTrace() {
        Installment installment = seedDueInstallment(newAccountRef(), new BigDecimal("1000000.00"));
        await("kỳ PAID").atMost(Duration.ofSeconds(90))
                .until(() -> "PAID".equals(scheduleStatus(installment)));

        List<JaegerSpan> trace = awaitTraceOf(installment);

        assertThat(trace).extracting(span -> span.service() + ": " + span.name()).containsExactlyInAnyOrder(
                "policy-service: PremiumDue",
                "policy-service: outbox PremiumDue",
                "payment-service: " + E2eEnvironment.PREMIUM_DUE + " receive",
                "payment-service: bank.debit",
                "payment-service: outbox PaymentSucceeded",
                "policy-service: " + E2eEnvironment.PAYMENT_SUCCEEDED + " receive");
        Set<String> spanIds = trace.stream().map(JaegerSpan::spanId).collect(Collectors.toSet());
        assertThat(trace).filteredOn(span -> span.parentId() == null).extracting(JaegerSpan::name)
                .containsExactly("PremiumDue");
        assertThat(trace).filteredOn(span -> span.parentId() != null)
                .allSatisfy(span -> assertThat(spanIds).contains(span.parentId()));
        assertThat(trace).filteredOn(span -> span.name().equals("bank.debit")).singleElement()
                .satisfies(span -> assertThat(span.tags()).containsEntry("outcome", "approved"));
    }

    @Test
    @DisplayName("Không có giao dịch thì không có vết: job quét và /actuator không lấp đầy nơi lưu")
    void shouldStaySilentWhileIdle() {
        Installment last = seedDueInstallment(newAccountRef(), new BigDecimal("1000000.00"));
        await("giao dịch cuối đã lên Jaeger đủ").atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
            assertThat(scheduleStatus(last)).isEqualTo("PAID");
            awaitTraceOf(last);
        });
        await("các giao dịch trước đã lên hết").during(Duration.ofSeconds(5)).atMost(Duration.ofSeconds(60))
                .untilAsserted(() -> assertThat(unsentEvents()).isZero());
        int before = env.jaeger().traceCount();
        assertThat(before).isPositive();

        await("30 giây yên lặng").during(Duration.ofSeconds(30)).atMost(Duration.ofSeconds(40))
                .pollInterval(Duration.ofSeconds(5)).untilAsserted(() -> {
                    env.services().forEach(ServiceProcess::isReady);
                    assertThat(env.jaeger().traceCount()).isEqualTo(before);
                });
    }

    @Test
    @DisplayName("Vết không chứa mã tài khoản, mã khách hàng hay URL đầy đủ, kể cả khi thu thất bại")
    void shouldKeepAccountAndCustomerOutOfTraces() {
        Installment paid = seedDueInstallment(newAccountRef(), new BigDecimal("1000000.00"));
        Installment unpaid = seedDueInstallment(newAccountRef(), BigDecimal.ZERO);
        await("một kỳ thu được, một kỳ không").atMost(Duration.ofSeconds(90)).untilAsserted(() -> {
            assertThat(scheduleStatus(paid)).isEqualTo("PAID");
            assertThat(policyStatus(unpaid)).isEqualTo("GRACE");
        });
        awaitTraceOf(paid);
        await("vết của lần thu thất bại").atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(tracesOf(unpaid)).isNotEmpty());

        String everything = env.jaeger().everything();
        assertThat(everything)
                .contains(paid.scheduleId().toString())
                .doesNotContain("ACCTKN", CUSTOMER, "http.url", PREMIUM.toPlainString());

        topUp(unpaid, new BigDecimal("1000000.00")); // thu xong, để không còn việc dở cho test khác
        await("thu lại xong").atMost(Duration.ofSeconds(90))
                .until(() -> "PAID".equals(scheduleStatus(unpaid)));
    }

    private Set<String> tracesOf(Installment installment) {
        return env.jaeger().traceIdsWithTag("policy-service", "installment_id", installment.scheduleId().toString());
    }

    /** Vết của kỳ phí, khi thanh cuối cùng (Policy ghi nhận kết quả) đã tới. */
    private List<JaegerSpan> awaitTraceOf(Installment installment) {
        List<JaegerSpan> trace = new ArrayList<>();
        await("vết của kỳ phí trên Jaeger").atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            Set<String> ids = tracesOf(installment);
            assertThat(ids).as("một kỳ phí, một vết").hasSize(1);
            trace.clear();
            trace.addAll(env.jaeger().trace(ids.iterator().next()));
            assertThat(trace).hasSizeGreaterThanOrEqualTo(6).extracting(JaegerSpan::name)
                    .contains("PremiumDue", "outbox PaymentSucceeded", E2eEnvironment.PAYMENT_SUCCEEDED + " receive");
        });
        return trace;
    }

    private int unsentEvents() {
        return policyDb().queryForObject("SELECT count(*) FROM policy.outbox_event WHERE status = 'NEW'", Integer.class)
                + paymentDb().queryForObject(
                        "SELECT count(*) FROM payment.outbox_event WHERE status = 'NEW'", Integer.class);
    }

    private void topUp(Installment installment, BigDecimal amount) {
        paymentDb().update("UPDATE mock_core_bank.account SET balance = balance + ? WHERE account_ref = ?",
                amount, installment.accountRef());
    }

    // ------------------------------------------------------------------ dữ liệu đầu vào

    private record Installment(UUID policyId, UUID scheduleId, String accountRef) {}

    private static String newAccountRef() {
        return "ACCTKN-E2E-" + UUID.randomUUID();
    }

    /** Tài khoản ngân hàng, hợp đồng ACTIVE (ân hạn 30 ngày) và kỳ 1 đến hạn ngay. */
    private Installment seedDueInstallment(String accountRef, BigDecimal openingBalance) {
        // Tài khoản phải có trước kỳ phí: job quét mỗi giây, thiếu tài khoản thì ngân hàng từ chối vĩnh viễn
        paymentDb().update(
                """
                INSERT INTO mock_core_bank.account (id, customer_ref, account_ref, currency, balance, status)
                VALUES (?, ?, ?, 'VND', ?, 'ACTIVE')
                """,
                UUID.randomUUID(),
                CUSTOMER,
                accountRef,
                openingBalance);
        LocalDate today = LocalDate.now(BUSINESS_ZONE);
        UUID policyId = UUID.randomUUID();
        policyDb().update(
                """
                INSERT INTO policy.policy (id, policy_number, product_code, customer_ref, debit_account_ref, status,
                    sum_insured, premium_amount, currency, payment_frequency, grace_period_days,
                    effective_date, expiry_date)
                VALUES (?, ?, ?, ?, ?, 'ACTIVE', 200000000, ?, 'VND', 'MONTHLY', 30, ?, ?)
                """,
                policyId,
                "E2E-" + policyId.toString().substring(0, 23),
                PRODUCT,
                CUSTOMER,
                accountRef,
                PREMIUM,
                Date.valueOf(today.minusMonths(1)),
                Date.valueOf(today.plusYears(1)));
        UUID scheduleId = UUID.randomUUID();
        policyDb().update(
                """
                INSERT INTO policy.premium_schedule (id, policy_id, installment_no, due_date, amount, currency, status,
                    collect_attempts, next_attempt_at)
                VALUES (?, ?, 1, ?, ?, 'VND', 'SCHEDULED', 0, ?)
                """,
                scheduleId,
                policyId,
                Date.valueOf(today),
                PREMIUM,
                // Giờ của JVM test, cùng đồng hồ với các service (không dùng now() của container)
                Timestamp.from(Instant.now().minusSeconds(1)));
        return new Installment(policyId, scheduleId, accountRef);
    }

    // ------------------------------------------------------------------ kiểm tra

    /**
     * Bất biến số 1 nhìn từ cả ba phía: Policy ghi nhận đúng payment thành công duy nhất của kỳ, và ngân hàng có
     * đúng một lệnh trừ thành công, một bút toán nợ, số dư giảm đúng một kỳ phí.
     */
    private void assertPaidExactlyOnce(Installment installment, BigDecimal openingBalance) {
        List<Map<String, Object>> succeeded = paymentDb().queryForList(
                """
                SELECT id, amount, bank_reference FROM payment.payment
                WHERE premium_schedule_id = ? AND status = 'SUCCEEDED'
                """,
                installment.scheduleId());
        assertThat(succeeded).as("payment SUCCEEDED của kỳ").hasSize(1);
        Map<String, Object> payment = succeeded.getFirst();
        assertThat((BigDecimal) payment.get("amount")).isEqualByComparingTo(PREMIUM);

        Map<String, Object> schedule = policyDb().queryForMap(
                "SELECT last_payment_id, paid_at FROM policy.premium_schedule WHERE id = ?",
                installment.scheduleId());
        assertThat(schedule.get("last_payment_id")).as("Policy ghi nhận đúng payment").isEqualTo(payment.get("id"));
        assertThat(schedule.get("paid_at")).isNotNull();

        List<Map<String, Object>> bankDebits = paymentDb().queryForList(
                """
                SELECT r.external_ref, r.bank_reference FROM mock_core_bank.debit_request r
                JOIN mock_core_bank.account a ON a.id = r.account_id
                WHERE a.account_ref = ? AND r.result = 'SUCCEEDED'
                """,
                installment.accountRef());
        assertThat(bankDebits).as("lệnh trừ thành công ở ngân hàng").singleElement().satisfies(debit -> {
            assertThat(debit.get("external_ref")).isEqualTo(payment.get("id"));
            assertThat(debit.get("bank_reference")).isEqualTo(payment.get("bank_reference"));
        });
        assertThat(paymentDb().queryForObject(
                        """
                        SELECT count(*) FROM mock_core_bank.ledger_entry l
                        JOIN mock_core_bank.account a ON a.id = l.account_id
                        WHERE a.account_ref = ? AND l.direction = 'D'
                        """,
                        Integer.class,
                        installment.accountRef()))
                .as("bút toán nợ")
                .isEqualTo(1);
        assertThat(paymentDb().queryForObject(
                        "SELECT balance FROM mock_core_bank.account WHERE account_ref = ?",
                        BigDecimal.class,
                        installment.accountRef()))
                .as("số dư sau khi thu")
                .isEqualByComparingTo(openingBalance.subtract(PREMIUM));
    }

    private String scheduleStatus(Installment installment) {
        return policyDb().queryForObject(
                "SELECT status FROM policy.premium_schedule WHERE id = ?", String.class, installment.scheduleId());
    }

    private int collectAttempts(Installment installment) {
        return policyDb().queryForObject(
                "SELECT collect_attempts FROM policy.premium_schedule WHERE id = ?",
                Integer.class,
                installment.scheduleId());
    }

    private String policyStatus(Installment installment) {
        return policyDb().queryForObject(
                "SELECT status FROM policy.policy WHERE id = ?", String.class, installment.policyId());
    }

    private List<String> policyHistory(Installment installment) {
        return policyDb().queryForList(
                """
                SELECT from_status || '>' || to_status FROM policy.policy_status_history
                WHERE policy_id = ? ORDER BY id
                """,
                String.class,
                installment.policyId());
    }

    private int premiumDueEvents(Installment installment) {
        return policyDb().queryForObject(
                """
                SELECT count(*) FROM policy.outbox_event
                WHERE event_type = 'PremiumDue' AND payload ->> 'premiumScheduleId' = ?
                """,
                Integer.class,
                installment.scheduleId().toString());
    }

    /** Payment của kỳ, cũ trước (id là UUIDv7 nên tăng theo thời gian tạo). */
    private List<Map<String, Object>> payments(Installment installment) {
        return paymentDb().queryForList(
                """
                SELECT id, status, failure_code FROM payment.payment
                WHERE premium_schedule_id = ? ORDER BY created_at, id
                """,
                installment.scheduleId());
    }

    private List<String> paymentHistory(UUID paymentId) {
        return paymentDb().queryForList(
                """
                SELECT coalesce(from_status, 'null') || '>' || to_status
                FROM payment.payment_status_history WHERE payment_id = ? ORDER BY id
                """,
                String.class,
                paymentId);
    }

    private JdbcTemplate policyDb() {
        return env.policyDb();
    }

    private JdbcTemplate paymentDb() {
        return env.paymentDb();
    }
}
