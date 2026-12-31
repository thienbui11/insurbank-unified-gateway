package com.insurbank.payment.support;

import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Nền cho integration test: PostgreSQL 16 thật (Flyway chạy V1-V5) và Redis thật, khởi động một lần cho mọi class
 * (singleton container) để Spring tái dùng context giữa các test.
 *
 * <p>Mỗi test tự tạo dữ liệu với id ngẫu nhiên nên không cần dọn bảng giữa các test.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
public abstract class AbstractPaymentIT {

    private static final String REDIS_PASSWORD = "it-redis";

    // Mỗi Spring context được cache (khác @MockitoBean / property) giữ một pool Hikari 20 kết nối:
    // nâng max_connections (mặc định 100) để nhiều context cùng sống không bị "too many clients"
    protected static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("payment_db")
            .withUsername("payment_app")
            .withPassword("it-password")
            .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=300");

    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine")
            .withCommand("redis-server", "--requirepass", REDIS_PASSWORD)
            .withExposedPorts(6379);

    static {
        POSTGRES.start();
        REDIS.start();
    }

    @DynamicPropertySource
    static void infrastructureProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        // Redisson kết nối Redis ngay khi khởi động context
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("spring.data.redis.password", () -> REDIS_PASSWORD);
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

    /** Tạo tài khoản ở ngân hàng giả lập, trả về {@code account_ref}. */
    protected String openAccount(String balance, String status) {
        String accountRef = "ACCTKN-IT-" + UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO mock_core_bank.account (id, customer_ref, account_ref, currency, balance, status)
                VALUES (?, ?, ?, 'VND', ?, ?)
                """,
                UUID.randomUUID(),
                "CUS-IT",
                accountRef,
                new BigDecimal(balance),
                status);
        return accountRef;
    }

    protected BigDecimal balanceOf(String accountRef) {
        return jdbc.queryForObject(
                "SELECT balance FROM mock_core_bank.account WHERE account_ref = ?", BigDecimal.class, accountRef);
    }

    protected void topUp(String accountRef, String amount) {
        jdbc.update(
                "UPDATE mock_core_bank.account SET balance = balance + ? WHERE account_ref = ?",
                new BigDecimal(amount),
                accountRef);
    }

    protected int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }
}
