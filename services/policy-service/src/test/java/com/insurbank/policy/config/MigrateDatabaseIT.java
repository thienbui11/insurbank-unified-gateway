package com.insurbank.policy.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Database riêng, còn trống: database dùng chung của các IT khác đã được migrate lúc Spring khởi động. */
@Testcontainers
class MigrateDatabaseIT {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("policy_db")
            .withUsername("policy_app")
            .withPassword("it-password")
            .withCommand("postgres", "-c", "fsync=off");

    @Test
    void shouldMigrateEmptyDatabaseThenDoNothingOnTheNextRun() throws SQLException {
        migrate(POSTGRES.getJdbcUrl()); // main phải trả về: Job chỉ xong khi tiến trình thoát

        assertThat(query("SELECT max(version::int) FROM policy.flyway_schema_history")).isEqualTo("8");
        assertThat(query("SELECT count(*) FROM policy.flyway_schema_history WHERE NOT success")).isEqualTo("0");
        String applied = query("SELECT count(*) FROM policy.flyway_schema_history");

        migrate(POSTGRES.getJdbcUrl());

        assertThat(query("SELECT count(*) FROM policy.flyway_schema_history")).isEqualTo(applied);
    }

    /** Trước ADR-0022 một người chi được một mình theo hai lối; dữ liệu đó không được làm hỏng lần triển khai V8. */
    @Test
    void shouldUpgradeDatabaseThatAlreadyHoldsSelfApprovedClaims() throws SQLException {
        execute(POSTGRES.getJdbcUrl(), "CREATE DATABASE upgrade_db");
        String url = POSTGRES.getJdbcUrl().replace("/policy_db", "/upgrade_db");
        Flyway.configure()
                .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .schemas("policy")
                .target("7")
                .load()
                .migrate();
        execute(url, """
                INSERT INTO policy.product (code, name, line_of_business) VALUES ('HEALTH_OLD', 'Sản phẩm thử', 'HEALTH');
                INSERT INTO policy.policy (id, policy_number, product_code, customer_ref, debit_account_ref, status,
                    sum_insured, premium_amount, payment_frequency, effective_date, expiry_date)
                VALUES (gen_random_uuid(), 'OLD-1', 'HEALTH_OLD', 'CUS-OLD', 'ACCTKN-OLD', 'ACTIVE',
                    200000000, 500000, 'MONTHLY', '2026-01-01', '2027-01-01')
                """);
        execute(url, """
                INSERT INTO policy.claim_submission (id, claim_id, policy_id, benefit, event_date, invoice_type, client_id,
                    idempotency_key, request_hash, submitted_by, status, ocr_job_id, assessment_id, assessment,
                    behavior_status, reviewed_by, decided_at, created_at, updated_at)
                SELECT gen_random_uuid(), 'CLM-OLD-REVIEW', id, 'OUTPATIENT', '2026-11-12', 'HOSPITAL', 'web', 'k-old-review',
                    repeat('a', 64), 'an', 'APPROVED', gen_random_uuid(), gen_random_uuid(), '{}',
                    'PROVIDED', 'an', now(), now(), now() FROM policy.policy
                """);
        execute(url, """
                INSERT INTO policy.claim (id, claim_id, policy_id, benefit, event_date, client_id, idempotency_key,
                    request_hash, status, decision, claimed_amount, proposed_amount, approved_amount, currency,
                    cited_clauses, fraud_score, approved_by, decided_at)
                SELECT gen_random_uuid(), 'CLM-OLD-DIRECT', id, 'OUTPATIENT', '2026-11-12', 'insurbank-web', 'k-old-direct',
                    repeat('b', 64), 'APPROVED', 'APPROVE', 10, 10, 10, 'VND', '{SK-1}', 0, 'an', now()
                FROM policy.policy
                """);

        migrate(url);

        assertThat(query(url, "SELECT max(version::int) FROM policy.flyway_schema_history")).isEqualTo("8");
        // Hai câu tìm hồ sơ cũ ghi trong ADR-0022
        assertThat(query(url, "SELECT claim_id FROM policy.claim_submission WHERE reviewed_by = submitted_by"))
                .isEqualTo("CLM-OLD-REVIEW");
        assertThat(query(url, """
                SELECT claim_id FROM policy.claim
                WHERE approved_by <> 'system:auto' AND client_id <> 'policy:claim-submission'
                """)).isEqualTo("CLM-OLD-DIRECT");
    }

    @Test
    void shouldFailWhenDatabaseIsUnreachable() {
        // Cổng 1 không ai nghe. main ném lỗi thì tiến trình thoát mã khác 0 và Kubernetes đánh dấu Job thất bại
        assertThatThrownBy(() -> migrate("jdbc:postgresql://localhost:1/policy_db"))
                .hasRootCauseInstanceOf(java.net.ConnectException.class);
    }

    private static void migrate(String jdbcUrl) {
        MigrateDatabase.main(new String[] {
            "--spring.datasource.url=" + jdbcUrl,
            "--spring.datasource.username=" + POSTGRES.getUsername(),
            "--spring.datasource.password=" + POSTGRES.getPassword()
        });
    }

    private static void execute(String url, String sql) throws SQLException {
        try (Connection connection =
                        DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String query(String sql) throws SQLException {
        return query(POSTGRES.getJdbcUrl(), sql);
    }

    private static String query(String url, String sql) throws SQLException {
        try (Connection connection =
                        DriverManager.getConnection(url, POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }
}
