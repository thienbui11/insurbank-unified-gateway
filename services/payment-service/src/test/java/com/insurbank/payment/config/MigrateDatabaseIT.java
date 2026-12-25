package com.insurbank.payment.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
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

        assertThat(query("SELECT max(version::int) FROM payment.flyway_schema_history")).isEqualTo("10");
        assertThat(query("SELECT count(*) FROM payment.flyway_schema_history WHERE NOT success")).isEqualTo("0");
        String applied = query("SELECT count(*) FROM payment.flyway_schema_history");

        migrate(POSTGRES.getJdbcUrl());

        assertThat(query("SELECT count(*) FROM payment.flyway_schema_history")).isEqualTo(applied);
    }

    @Test
    void shouldFailWhenDatabaseIsUnreachable() {
        // Cổng 1 không ai nghe. main ném lỗi thì tiến trình thoát mã khác 0 và Kubernetes đánh dấu Job thất bại
        assertThatThrownBy(() -> migrate("jdbc:postgresql://localhost:1/payment_db"))
                .hasRootCauseInstanceOf(java.net.ConnectException.class);
    }

    private static void migrate(String jdbcUrl) {
        MigrateDatabase.main(new String[] {
            "--spring.profiles.active=local",
            "--spring.datasource.url=" + jdbcUrl,
            "--spring.datasource.username=" + POSTGRES.getUsername(),
            "--spring.datasource.password=" + POSTGRES.getPassword()
        });
    }

    private static String query(String sql) throws SQLException {
        try (Connection connection = DriverManager.getConnection(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                Statement statement = connection.createStatement();
                ResultSet row = statement.executeQuery(sql)) {
            row.next();
            return row.getString(1);
        }
    }
}
