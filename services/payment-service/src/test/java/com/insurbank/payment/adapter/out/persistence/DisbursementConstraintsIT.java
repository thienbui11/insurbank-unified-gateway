package com.insurbank.payment.adapter.out.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.payment.support.AbstractPaymentIT;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

/**
 * Luật "mỗi hồ sơ một lệnh chi chưa thất bại" do database giữ (V11, ADR-0023). Chèn bằng SQL, không qua adapter: đây là
 * chốt cho những đường vào mà code của mình không kiểm được (code sai, pod bản cũ, câu SQL tay).
 */
class DisbursementConstraintsIT extends AbstractPaymentIT {

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "PROCESSING", "UNKNOWN", "SUCCEEDED"})
    @DisplayName("Hồ sơ còn một lệnh chi chưa thất bại thì không chèn được lệnh thứ hai")
    void shouldRejectSecondActivePayoutForSameClaim(String activeStatus) {
        String claimId = claimId();
        UUID failed = insertFirst(claimId, "FAILED");
        UUID active = insertRetry(claimId, failed, activeStatus);

        // retry_of trỏ tới lệnh khác nên khóa idempotency không trùng: chỉ còn index mới chặn
        assertThatThrownBy(() -> insertRetry(claimId, active, "PROCESSING"))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("uq_disbursement_active_per_claim");
    }

    @Test
    void shouldAllowNewPayoutAfterFailedOne() {
        String claimId = claimId();
        UUID first = insertFirst(claimId, "FAILED");
        UUID second = insertRetry(claimId, first, "FAILED");

        insertRetry(claimId, second, "PROCESSING");

        assertThat(count("SELECT count(*) FROM payment.disbursement WHERE claim_id = ?", claimId)).isEqualTo(3);
    }

    @Test
    @DisplayName("Một lệnh thất bại chỉ sinh một lệnh chi lại, kể cả khi lệnh chi lại đó cũng thất bại")
    void shouldRejectSecondRetryOfSameFailedPayout() {
        String claimId = claimId();
        UUID failed = insertFirst(claimId, "FAILED");
        insertRetry(claimId, failed, "FAILED");

        assertThatThrownBy(() -> insertRetry(claimId, failed, "PROCESSING"))
                .isInstanceOf(DuplicateKeyException.class)
                .hasMessageContaining("uq_disbursement_idempotency");
    }

    @Test
    void shouldRejectRetryWithoutRequesterOrWithWrongKey() {
        String claimId = claimId();
        UUID failed = insertFirst(claimId, "FAILED");

        assertThatThrownBy(() -> insert(claimId, "retry:" + failed, "PROCESSING", failed, null))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_disbursement_requested_by");
        assertThatThrownBy(() -> insert(claimId, "retry:" + UUID.randomUUID(), "PROCESSING", failed, "reviewer"))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_disbursement_key");
        assertThatThrownBy(() -> insert(claimId(), "claim:" + claimId, "PROCESSING", null, null))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_disbursement_key");
    }

    @Test
    @DisplayName("Pod bản liền trước vẫn chèn được lệnh chi lần đầu sau khi V11 đã chạy (ADR-0021)")
    void shouldAcceptInsertOfPreviousVersion() {
        // Chép nguyên từ JdbcDisbursementPersistenceAdapter trước V11
        String previousVersionInsert = """
                INSERT INTO payment.disbursement
                    (id, claim_id, idempotency_key, policy_id, source_event_id, payout_account_ref, amount, currency,
                     status, version, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, now(), now())
                ON CONFLICT (idempotency_key) DO NOTHING
                """;
        String claimId = claimId();
        Object[] row = {
            UUID.randomUUID(), claimId, "claim:" + claimId, UUID.randomUUID(), UUID.randomUUID(), "ACCTKN-IT",
            new java.math.BigDecimal("8000000"), "VND", "PENDING"
        };

        assertThat(jdbc.update(previousVersionInsert, row)).isEqualTo(1);
        row[0] = UUID.randomUUID();
        assertThat(jdbc.update(previousVersionInsert, row)).as("giao lại").isZero();
    }

    // ------------------------------------------------------------------ hỗ trợ

    private UUID insertFirst(String claimId, String status) {
        return insert(claimId, "claim:" + claimId, status, null, null);
    }

    private UUID insertRetry(String claimId, UUID retryOf, String status) {
        return insert(claimId, "retry:" + retryOf, status, retryOf, "reviewer");
    }

    private UUID insert(String claimId, String key, String status, UUID retryOf, String requestedBy) {
        UUID id = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO payment.disbursement
                    (id, claim_id, idempotency_key, policy_id, source_event_id, payout_account_ref, amount, currency,
                     status, bank_reference, failure_code, retry_of, requested_by, created_at, updated_at, completed_at)
                VALUES (?, ?, ?, ?, ?, 'ACCTKN-IT', 8000000, 'VND', ?, ?, ?, ?, ?, now(), now(),
                        CASE WHEN ? THEN now() END)
                """,
                id,
                claimId,
                key,
                UUID.randomUUID(),
                UUID.randomUUID(),
                status,
                status.equals("SUCCEEDED") ? "MCB-IT" : null,
                status.equals("FAILED") ? "ACCOUNT_BLOCKED" : null,
                retryOf,
                requestedBy,
                status.equals("SUCCEEDED") || status.equals("FAILED"));
        return id;
    }

    private static String claimId() {
        return "CLM-IT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }
}
