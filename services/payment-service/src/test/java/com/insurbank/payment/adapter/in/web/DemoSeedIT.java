package com.insurbank.payment.adapter.in.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.insurbank.payment.support.AbstractPaymentIT;
import java.nio.file.Path;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Nạp đúng file {@code mock-data/seed/payment_seed.sql} ({@code make seed-local}) rồi đọc đặc trưng hành vi qua API, tại
 * ngày sự cố của từng ca demo (các ca có sẵn trên trang web của Gateway).
 *
 * <p>Golden Fraud Score của demo chỉ đúng khi đặc trưng đúng: H5 phải bật {@code BEHAVIOR_ANOMALY} bên AI (tài khoản
 * dưới 90 ngày, không lương, tiền cá nhân vào trước kỳ phí), còn golden của các ca khác tính không có tín hiệu này nên
 * tài khoản của chúng phải "sạch". Sửa seed làm lệch demo thì test này đỏ trước.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class DemoSeedIT extends AbstractPaymentIT {

    private static final Path SEED = Path.of("..", "..", "mock-data", "seed", "payment_seed.sql");
    /** Tài khoản của seed; tài khoản do IT khác tạo có dạng {@code ACCTKN-IT-...}. */
    private static final String SEED_ACCOUNTS = "ACCTKN-0%";

    private static final String LEDGER_ROWS =
            """
            SELECT count(*) FROM mock_core_bank.ledger_entry e
            JOIN mock_core_bank.account a ON a.id = e.account_id
            WHERE a.account_ref LIKE ?
            """;

    @Autowired
    private MockMvc mvc;

    @Autowired
    private DataSource dataSource;

    @BeforeEach
    void loadSeed() {
        runSeed();
    }

    @ParameterizedTest(name = "{0}: {1} tại {2}")
    @CsvSource({
        "H1, ACCTKN-00187-01, 2026-10-02, 2761, 1, false",
        "H4, ACCTKN-00376-01, 2026-10-11, 3793, 3, false",
        "H5, ACCTKN-00932-01, 2026-10-24,   39, 0, true",
        "M4, ACCTKN-00118-01, 2026-11-02, 2450, 3, false",
        "E3, ACCTKN-00488-01, 2026-11-12, 2991, 3, false",
        "E2, ACCTKN-00415-01, 2026-11-05, 1983, 3, false"
    })
    @DisplayName("Đặc trưng hành vi của tài khoản seed tại ngày sự cố khớp giả định của golden")
    void shouldGiveEachDemoCaseTheBehaviorItsGoldenAssumes(
            String demoCase, String account, String eventDate, int ageDays, int salaryCredits, boolean thirdParty)
            throws Exception {
        mvc.perform(get("/v1/accounts/" + account + "/behavior-features")
                        .param("asOf", eventDate)
                        .with(jwt().authorities(new SimpleGrantedAuthority("SCOPE_accounts:behavior:read"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.accountAgeDays").value(ageDays))
                .andExpect(jsonPath("$.salaryCredits3m").value(salaryCredits))
                .andExpect(jsonPath("$.thirdPartyCreditBeforePremium").value(thirdParty));
    }

    @Test
    @DisplayName("Mọi tài khoản của ca demo đang ACTIVE: lệnh chi của ca được duyệt (H1, H5, E3, E2) thành công")
    void shouldKeepEveryDemoAccountActive() {
        assertThat(jdbc.queryForList(
                        """
                        SELECT account_ref || ':' || status FROM mock_core_bank.account
                        WHERE account_ref IN ('ACCTKN-00187-01', 'ACCTKN-00376-01', 'ACCTKN-00932-01',
                                              'ACCTKN-00118-01', 'ACCTKN-00488-01', 'ACCTKN-00415-01')
                        """,
                        String.class))
                .containsExactlyInAnyOrder(
                        "ACCTKN-00187-01:ACTIVE",
                        "ACCTKN-00376-01:ACTIVE",
                        "ACCTKN-00932-01:ACTIVE",
                        "ACCTKN-00118-01:ACTIVE",
                        "ACCTKN-00488-01:ACTIVE",
                        "ACCTKN-00415-01:ACTIVE");
    }

    @Test
    @DisplayName("Sổ cái seed nhất quán: mỗi bút toán cộng hoặc trừ đúng số dư trước đó, số dư tài khoản bằng bút toán cuối")
    void shouldKeepLedgersConsistentWithBalances() {
        assertThat(jdbc.queryForList(
                        """
                        SELECT a.account_ref || ' ' || e.booked_at
                        FROM (SELECT account_id, booked_at, direction, amount, balance_after,
                                     lag(balance_after) OVER (PARTITION BY account_id ORDER BY booked_at, id) AS previous
                              FROM mock_core_bank.ledger_entry) e
                        JOIN mock_core_bank.account a ON a.id = e.account_id
                        WHERE a.account_ref LIKE ? AND e.previous IS NOT NULL
                          AND e.balance_after <> e.previous + CASE e.direction WHEN 'C' THEN e.amount ELSE -e.amount END
                        """,
                        String.class,
                        SEED_ACCOUNTS))
                .as("bút toán có balance_after sai")
                .isEmpty();
        assertThat(jdbc.queryForList(
                        """
                        SELECT a.account_ref FROM mock_core_bank.account a
                        JOIN LATERAL (SELECT balance_after FROM mock_core_bank.ledger_entry e WHERE e.account_id = a.id
                                      ORDER BY booked_at DESC, id DESC LIMIT 1) last ON true
                        WHERE a.account_ref LIKE ? AND a.balance <> last.balance_after
                        """,
                        String.class,
                        SEED_ACCOUNTS))
                .as("tài khoản có số dư khác bút toán cuối")
                .isEmpty();
    }

    @Test
    @DisplayName("DB đã seed bằng bản cũ (E2 bị phong tỏa): chạy lại seed mở khóa E2, không nhân đôi sổ cái hay payment")
    void shouldUpgradeOlderSeedWithoutDuplicatingRows() {
        jdbc.update("UPDATE mock_core_bank.account SET status = 'FROZEN' WHERE account_ref = 'ACCTKN-00415-01'");
        int ledgerRows = count(LEDGER_ROWS, SEED_ACCOUNTS);
        int payments = count("SELECT count(*) FROM payment.payment WHERE debit_account_ref LIKE ?", SEED_ACCOUNTS);

        runSeed();

        assertThat(jdbc.queryForObject(
                        "SELECT status FROM mock_core_bank.account WHERE account_ref = 'ACCTKN-00415-01'", String.class))
                .isEqualTo("ACTIVE");
        assertThat(count(LEDGER_ROWS, SEED_ACCOUNTS)).isEqualTo(ledgerRows);
        assertThat(count("SELECT count(*) FROM payment.payment WHERE debit_account_ref LIKE ?", SEED_ACCOUNTS))
                .isEqualTo(payments);
    }

    private void runSeed() {
        new ResourceDatabasePopulator(false, false, "UTF-8", new FileSystemResource(SEED)).execute(dataSource);
    }
}
