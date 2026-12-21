package com.insurbank.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Kiểm chi bồi thường từ phía Payment và ngân hàng giả lập, dùng chung cho các test chi tiền (duyệt qua API, hồ sơ nộp
 * qua web).
 */
final class PayoutChecks {

    private final JdbcTemplate paymentDb;

    PayoutChecks(JdbcTemplate paymentDb) {
        this.paymentDb = paymentDb;
    }

    /** Trạng thái các lệnh chi của một hợp đồng, theo thứ tự tạo. */
    List<String> disbursementStatuses(UUID policyId) {
        return paymentDb.queryForList(
                "SELECT status FROM payment.disbursement WHERE policy_id = ? ORDER BY created_at, id",
                String.class,
                policyId);
    }

    /**
     * Bất biến "không chi hai lần" nhìn từ ngân hàng: mỗi lệnh chi thành công đúng một lệnh ghi có, đúng một bút toán
     * có, {@code bank_reference} khớp, số dư cuối đúng.
     */
    void assertCreditedExactly(String accountRef, int credits, BigDecimal expectedBalance) {
        List<Map<String, Object>> bankCredits = paymentDb.queryForList(
                """
                SELECT r.external_ref, r.bank_reference, d.bank_reference AS disbursement_ref
                FROM mock_core_bank.credit_request r
                JOIN mock_core_bank.account a ON a.id = r.account_id
                LEFT JOIN payment.disbursement d ON d.id = r.external_ref
                WHERE a.account_ref = ? AND r.result = 'SUCCEEDED'
                """,
                accountRef);
        assertThat(bankCredits).as("lệnh ghi có thành công ở ngân hàng").hasSize(credits).allSatisfy(credit ->
                assertThat(credit.get("bank_reference")).isEqualTo(credit.get("disbursement_ref")));
        assertThat(paymentDb.queryForObject(
                        """
                        SELECT count(*) FROM mock_core_bank.ledger_entry l
                        JOIN mock_core_bank.account a ON a.id = l.account_id
                        WHERE a.account_ref = ? AND l.direction = 'C' AND l.category = 'CLAIM_PAYOUT'
                        """,
                        Integer.class,
                        accountRef))
                .as("bút toán có")
                .isEqualTo(credits);
        assertThat(paymentDb.queryForObject(
                        "SELECT balance FROM mock_core_bank.account WHERE account_ref = ?",
                        BigDecimal.class,
                        accountRef))
                .as("số dư sau khi chi")
                .isEqualByComparingTo(expectedBalance);
    }
}
