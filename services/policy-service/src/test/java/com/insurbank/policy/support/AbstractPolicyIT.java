package com.insurbank.policy.support;

import java.math.BigDecimal;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Nền cho integration test: PostgreSQL 16 thật (Flyway chạy mọi migration), khởi động một lần cho mọi class (singleton
 * container) để Spring tái dùng context giữa các test. Mỗi test tự tạo hợp đồng với id ngẫu nhiên nên không cần dọn.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
public abstract class AbstractPolicyIT {

    protected static final String PREMIUM = "500000";

    // Mỗi Spring context được cache giữ một pool Hikari 20 kết nối: nâng max_connections để nhiều context cùng sống
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("policy_db")
            .withUsername("policy_app")
            .withPassword("it-password")
            .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=300");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void infrastructureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    /**
     * Chạy {@code action} trong lúc PostgreSQL đứng hình: kết nối còn mở nhưng không trả lời. Khác với DB đã tắt, khi đó
     * kết nối bị từ chối ngay.
     */
    protected static <T> T whileDatabaseHangs(Callable<T> action) throws Exception {
        String container = POSTGRES.getContainerId();
        POSTGRES.getDockerClient().pauseContainerCmd(container).exec();
        try {
            return action.call();
        } finally {
            POSTGRES.getDockerClient().unpauseContainerCmd(container).exec();
        }
    }

    @Autowired
    protected JdbcTemplate jdbc;

    /** Tạo hợp đồng (dữ liệu hư cấu), trả về id. */
    protected UUID insertPolicy(String status, int gracePeriodDays) {
        ensureTestProduct();
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO policy.policy (id, policy_number, product_code, customer_ref, debit_account_ref, status,
                    sum_insured, premium_amount, currency, payment_frequency, grace_period_days,
                    effective_date, expiry_date)
                VALUES (?, ?, 'HEALTH_IT', ?, ?, ?, 200000000, ?, 'VND', 'MONTHLY', ?, DATE '2026-01-01', DATE '2027-01-01')
                """,
                id,
                "IT-" + id.toString().substring(0, 23),
                "CUS-IT",
                "ACCTKN-IT-" + id,
                status,
                new BigDecimal(PREMIUM),
                gracePeriodDays);
        return id;
    }

    /** Tạo một kỳ phí, trả về id ({@code premiumScheduleId}). */
    protected UUID insertSchedule(
            UUID policyId, int installmentNo, LocalDate dueDate, String status, int attempts, Instant nextAttemptAt) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO policy.premium_schedule (id, policy_id, installment_no, due_date, amount, currency, status,
                    collect_attempts, next_attempt_at)
                VALUES (?, ?, ?, ?, ?, 'VND', ?, ?, ?)
                """,
                id,
                policyId,
                installmentNo,
                Date.valueOf(dueDate),
                new BigDecimal(PREMIUM),
                status,
                attempts,
                nextAttemptAt == null ? null : Timestamp.from(nextAttemptAt));
        return id;
    }

    /**
     * Hạn mức của sản phẩm {@code HEALTH_IT} (giống HEALTH_GOLD): nội trú 100 triệu/năm, ngoại trú không hạn mức năm.
     * Hợp đồng của {@link #insertPolicy} có năm hợp đồng 2026-01-01 .. 2027-01-01.
     */
    protected void insertHealthBenefitLimits() {
        ensureTestProduct();
        jdbc.update("""
                INSERT INTO policy.product_benefit_limit (product_code, benefit, limit_basis, annual_limit, currency)
                VALUES ('HEALTH_IT', 'INPATIENT', 'FIXED', 100000000, 'VND'),
                       ('HEALTH_IT', 'OUTPATIENT', 'NONE', NULL, 'VND')
                ON CONFLICT DO NOTHING
                """);
    }

    /**
     * Sản phẩm {@code HEALTH_IT} dùng chung cho mọi IT. Container PostgreSQL sống suốt lượt chạy và thứ tự các lớp IT
     * không cố định, nên hàm nào cần sản phẩm (hợp đồng, hạn mức theo sản phẩm) cũng tự tạo trước, không trông vào
     * lớp IT khác đã chạy trước.
     */
    private void ensureTestProduct() {
        jdbc.update("""
                INSERT INTO policy.product (code, name, line_of_business) VALUES ('HEALTH_IT', 'IT', 'HEALTH')
                ON CONFLICT (code) DO NOTHING
                """);
    }

    /** Hạn mức nội trú năm 2026 đã dùng {@code used} (VD 92 triệu cho ca E2). */
    protected void insertInpatientUsage(UUID policyId, String used) {
        jdbc.update(
                """
                INSERT INTO policy.claim_limit
                    (policy_id, benefit, period_start, period_end, limit_amount, used_amount, currency)
                VALUES (?, 'INPATIENT', DATE '2026-01-01', DATE '2027-01-01', 100000000, ?, 'VND')
                """,
                policyId,
                new BigDecimal(used));
    }

    protected BigDecimal inpatientUsed(UUID policyId) {
        return jdbc.queryForObject(
                "SELECT used_amount FROM policy.claim_limit WHERE policy_id = ? AND benefit = 'INPATIENT'",
                BigDecimal.class,
                policyId);
    }

    protected String scheduleStatus(UUID scheduleId) {
        return jdbc.queryForObject("SELECT status FROM policy.premium_schedule WHERE id = ?", String.class, scheduleId);
    }

    protected String policyStatus(UUID policyId) {
        return jdbc.queryForObject("SELECT status FROM policy.policy WHERE id = ?", String.class, policyId);
    }

    protected int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }
}
