package com.insurbank.payment.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Database riêng, còn trống: database dùng chung của các IT khác đã được migrate lúc Spring khởi động. */
@Testcontainers
class MigrateDatabaseIT {

    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("payment_db")
            .withUsername("payment_app")
            .withPassword("it-password")
            .withCommand("postgres", "-c", "fsync=off");

    @Test
    void shouldMigrateEmptyDatabaseThenDoNothingOnTheNextRun() throws SQLException {
        migrate(POSTGRES.getJdbcUrl()); // main phải trả về: Job chỉ xong khi tiến trình thoát

        assertThat(query("SELECT max(version::int) FROM payment.flyway_schema_history")).isEqualTo("11");
        assertThat(query("SELECT count(*) FROM payment.flyway_schema_history WHERE NOT success")).isEqualTo("0");
        String applied = query("SELECT count(*) FROM payment.flyway_schema_history");

        migrate(POSTGRES.getJdbcUrl());

        assertThat(query("SELECT count(*) FROM payment.flyway_schema_history")).isEqualTo(applied);
    }

    @Test
    void shouldAddRetryColumnsToExistingPayouts() throws SQLException {
        execute(POSTGRES.getJdbcUrl(), "CREATE DATABASE upgrade_db");
        String url = POSTGRES.getJdbcUrl().replace("/payment_db", "/upgrade_db");
        migrate(url, "--spring.flyway.target=10");
        execute(url, """
                INSERT INTO payment.disbursement (id, claim_id, idempotency_key, policy_id, source_event_id,
                    payout_account_ref, amount, currency, status, bank_reference, failure_code, created_at, updated_at,
                    completed_at)
                VALUES
                    (gen_random_uuid(), 'CLM-OLD-FAILED', 'claim:CLM-OLD-FAILED', gen_random_uuid(), gen_random_uuid(),
                     'ACCTKN-OLD', 8000000, 'VND', 'FAILED', NULL, 'ACCOUNT_BLOCKED', now(), now(), now()),
                    (gen_random_uuid(), 'CLM-OLD-PAID', 'claim:CLM-OLD-PAID', gen_random_uuid(), gen_random_uuid(),
                     'ACCTKN-OLD', 8000000, 'VND', 'SUCCEEDED', 'MCB-OLD', NULL, now(), now(), now())
                """);

        migrate(url);

        assertThat(query(url, "SELECT max(version::int) FROM payment.flyway_schema_history")).isEqualTo("11");
        assertThat(query(url, """
                SELECT string_agg(claim_id || ':' || status, ',' ORDER BY claim_id) FROM payment.disbursement
                WHERE retry_of IS NULL AND requested_by IS NULL
                """)).isEqualTo("CLM-OLD-FAILED:FAILED,CLM-OLD-PAID:SUCCEEDED");
    }

    @Test
    void shouldFailWhenDatabaseIsUnreachable() {
        // Cổng 1 không ai nghe. main ném lỗi thì tiến trình thoát mã khác 0 và Kubernetes đánh dấu Job thất bại
        assertThatThrownBy(() -> migrate("jdbc:postgresql://localhost:1/payment_db"))
                .hasRootCauseInstanceOf(java.net.ConnectException.class);
    }

    private static void migrate(String jdbcUrl, String... moreArgs) {
        List<String> args = new ArrayList<>(List.of(
                "--spring.profiles.active=local",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + POSTGRES.getUsername(),
                "--spring.datasource.password=" + POSTGRES.getPassword()));
        args.addAll(List.of(moreArgs));
        MigrateDatabase.main(args.toArray(String[]::new));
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
