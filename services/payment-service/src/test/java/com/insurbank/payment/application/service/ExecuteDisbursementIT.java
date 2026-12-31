package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementResult;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankCreditOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.CreditInquiry;
import com.insurbank.payment.application.port.out.CoreBankPort.CreditInstruction;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.support.AbstractPaymentIT;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;

/**
 * Chi bồi thường với PostgreSQL thật và ngân hàng giả lập: inbox, unique {@code claim:{claimId}}, ngân hàng idempotent
 * theo {@code external_ref}. Bằng chứng cho bất biến "một ClaimApproved giao lặp hay đồng thời thì đúng một lệnh ghi
 * có" (thiết kế tuần 9, mục 1).
 */
class ExecuteDisbursementIT extends AbstractPaymentIT {

    private static final String PAYOUT = "8000000";
    private static final UUID POLICY_ID = UUID.randomUUID();

    @Autowired
    private ExecuteDisbursementUseCase useCase;

    @Autowired
    private CoreBankPort coreBank;

    @Test
    @DisplayName("Một ClaimApproved giao 10 lần cùng lúc: đúng 1 lệnh chi SUCCEEDED, số dư tăng đúng 1 lần")
    void tenConcurrentDeliveriesOfSameEventCreditExactlyOnce() throws Exception {
        String account = openAccount("1000000", "ACTIVE");
        String claimId = claimId();
        UUID eventId = UUID.randomUUID();

        List<DisbursementResult> results = runConcurrently(10, i -> command(eventId, claimId, account));

        UUID disbursementId = results.getFirst().disbursementId();
        assertThat(results).allSatisfy(r -> assertThat(r.disbursementId()).isEqualTo(disbursementId));
        assertThat(results).filteredOn(r -> !r.replayed()).hasSize(1);
        assertCreditedOnce(claimId, account, disbursementId, "9000000");
        assertThat(count("SELECT count(*) FROM payment.processed_event WHERE event_id = ?", eventId))
                .as("inbox ghi đúng một lần")
                .isEqualTo(1);
        assertThat(history(disbursementId))
                .containsExactly("null>PENDING", "PENDING>PROCESSING", "PROCESSING>SUCCEEDED");
    }

    @Test
    @DisplayName("10 sự kiện khác eventId cho cùng một claim, đồng thời: vẫn chỉ 1 lệnh chi (unique claim:{claimId})")
    void concurrentEventsForSameClaimCreditExactlyOnce() throws Exception {
        String account = openAccount("0", "ACTIVE");
        String claimId = claimId();

        List<DisbursementResult> results = runConcurrently(10, i -> command(UUID.randomUUID(), claimId, account));

        UUID disbursementId = results.getFirst().disbursementId();
        assertThat(results).allSatisfy(r -> assertThat(r.disbursementId()).isEqualTo(disbursementId));
        assertCreditedOnce(claimId, account, disbursementId, PAYOUT);
    }

    @Test
    @DisplayName("20 claim, mỗi claim 10 sự kiện cùng lúc: không luồng nào nhận lỗi trùng khóa, mỗi claim một lệnh chi")
    void shouldNotFailAnyDeliveryWhenManyClaimsRace() throws Exception {
        String account = openAccount("0", "ACTIVE");

        // Mỗi claim là một lần đua riêng. Bảng có hai unique index: INSERT chỉ bỏ qua xung đột ở một index thì hơn 40% số
        // claim có luồng nhận lỗi trùng khóa hoặc deadlock (đo ngày 29/12/2026), nên 20 claim đủ để bắt được lỗi đó.
        for (int i = 0; i < 20; i++) {
            String claimId = claimId();
            List<DisbursementResult> results =
                    runConcurrently(10, n -> command(UUID.randomUUID(), claimId, account));

            assertThat(results).extracting(DisbursementResult::disbursementId).hasSize(10).containsOnly(
                    results.getFirst().disbursementId());
            assertThat(count("SELECT count(*) FROM payment.disbursement WHERE claim_id = ?", claimId)).isEqualTo(1);
        }
        assertThat(balanceOf(account)).isEqualByComparingTo("160000000");
    }

    @Test
    @DisplayName("Tài khoản nhận bị phong tỏa → FAILED (ACCOUNT_BLOCKED), số dư không đổi, giao lại không chi")
    void frozenAccountFailsWithoutCredit() {
        String account = openAccount("500000", "FROZEN");
        String claimId = claimId();
        UUID eventId = UUID.randomUUID();

        DisbursementResult result = useCase.execute(command(eventId, claimId, account));
        DisbursementResult replay = useCase.execute(command(eventId, claimId, account));

        assertThat(result.status()).isEqualTo(DisbursementStatus.FAILED);
        assertThat(result.failureCode()).isEqualTo("ACCOUNT_BLOCKED");
        assertThat(replay.replayed()).isTrue();
        assertThat(balanceOf(account)).isEqualByComparingTo("500000");
        assertThat(jdbc.queryForObject(
                        "SELECT result FROM mock_core_bank.credit_request WHERE external_ref = ?",
                        String.class,
                        result.disbursementId()))
                .isEqualTo("ACCOUNT_BLOCKED");
        assertThat(jdbc.queryForObject(
                        "SELECT completed_at IS NOT NULL FROM payment.disbursement WHERE id = ?",
                        Boolean.class,
                        result.disbursementId()))
                .isTrue();
    }

    @Test
    @DisplayName("Tài khoản không tồn tại → FAILED (ACCOUNT_NOT_FOUND)")
    void unknownAccountFails() {
        DisbursementResult result = useCase.execute(command(UUID.randomUUID(), claimId(), "ACCTKN-IT-MISSING"));

        assertThat(result.status()).isEqualTo(DisbursementStatus.FAILED);
        assertThat(result.failureCode()).isEqualTo("ACCOUNT_NOT_FOUND");
    }

    @Test
    @DisplayName("Ngân hàng giả lập: cùng external_ref ghi có 1 lần, tra cứu được; lệnh quá hạn bị từ chối, không ghi")
    void mockBankCreditIsIdempotentAndQueryable() {
        String account = openAccount("0", "ACTIVE");
        UUID ref = UUID.randomUUID();
        CreditInstruction instruction =
                new CreditInstruction(ref, account, Money.of("100000", "VND"), Instant.now().plusSeconds(120));

        BankCreditOutcome first = coreBank.credit(instruction);
        BankCreditOutcome second = coreBank.credit(instruction);

        assertThat(first).isInstanceOf(BankCreditOutcome.Credited.class);
        assertThat(second).isEqualTo(first);
        assertThat(balanceOf(account)).isEqualByComparingTo("100000");
        assertThat(coreBank.inquireCredit(ref))
                .isEqualTo(new CreditInquiry.Credited(((BankCreditOutcome.Credited) first).bankReference()));
        assertThat(ledgerCredits(account)).isEqualTo(1);

        UUID expiredRef = UUID.randomUUID();
        BankCreditOutcome expired = coreBank.credit(
                new CreditInstruction(expiredRef, account, Money.of("1", "VND"), Instant.now().minusSeconds(1)));
        assertThat(expired)
                .isEqualTo(new BankCreditOutcome.Declined("INSTRUCTION_EXPIRED", "Lệnh ghi có đã hết hiệu lực"));
        assertThat(coreBank.inquireCredit(expiredRef)).isEqualTo(new CreditInquiry.NotFound());
        assertThat(balanceOf(account)).isEqualByComparingTo("100000");
    }

    @Test
    @DisplayName("CHECK ở DB chặn lệnh chi sai: khóa idempotency không khớp claim, SUCCEEDED không có bankReference")
    void databaseRejectsInvalidDisbursements() {
        String insert = """
                INSERT INTO payment.disbursement
                    (id, claim_id, idempotency_key, policy_id, source_event_id, payout_account_ref, amount, currency,
                     status, bank_reference, created_at, updated_at, completed_at)
                VALUES (?, 'CLM-IT-CHECK', ?, ?, ?, 'ACC', 1, 'VND', ?, ?, now(), now(), ?)
                """;
        assertThatThrownBy(() -> jdbc.update(insert, UUID.randomUUID(), "claim:OTHER", UUID.randomUUID(),
                        UUID.randomUUID(), "PROCESSING", null, null))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_disbursement_key");
        assertThatThrownBy(() -> jdbc.update(insert, UUID.randomUUID(), "claim:CLM-IT-CHECK", UUID.randomUUID(),
                        UUID.randomUUID(), "SUCCEEDED", null, Timestamp.from(Instant.now())))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("ck_disbursement_succeeded_ref");
    }

    // ------------------------------------------------------------------ hỗ trợ

    private List<DisbursementResult> runConcurrently(int threads, IntFunction<ExecuteDisbursementCommand> commands)
            throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<DisbursementResult>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                ExecuteDisbursementCommand command = commands.apply(i);
                futures.add(pool.submit(() -> {
                    start.await();
                    return useCase.execute(command);
                }));
            }
            start.countDown();
            List<DisbursementResult> results = new ArrayList<>();
            for (Future<DisbursementResult> f : futures) {
                results.add(f.get(60, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private void assertCreditedOnce(String claimId, String account, UUID disbursementId, String expectedBalance) {
        assertThat(count("SELECT count(*) FROM payment.disbursement WHERE claim_id = ?", claimId))
                .as("một lệnh chi cho claim")
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                        "SELECT status FROM payment.disbursement WHERE id = ?", String.class, disbursementId))
                .isEqualTo("SUCCEEDED");
        assertThat(count("SELECT count(*) FROM mock_core_bank.credit_request WHERE external_ref = ?", disbursementId))
                .as("ngân hàng nhận đúng một lệnh ghi có")
                .isEqualTo(1);
        assertThat(ledgerCredits(account)).isEqualTo(1);
        assertThat(balanceOf(account)).as("số dư tăng đúng một lần").isEqualByComparingTo(expectedBalance);
    }

    private int ledgerCredits(String account) {
        return count(
                "SELECT count(*) FROM mock_core_bank.ledger_entry le"
                        + " JOIN mock_core_bank.account a ON a.id = le.account_id"
                        + " WHERE a.account_ref = ? AND le.direction = 'C' AND le.category = 'CLAIM_PAYOUT'",
                account);
    }

    private List<String> history(UUID disbursementId) {
        return jdbc.queryForList(
                "SELECT coalesce(from_status, 'null') || '>' || to_status FROM payment.disbursement_status_history"
                        + " WHERE disbursement_id = ? ORDER BY id",
                String.class,
                disbursementId);
    }

    private static String claimId() {
        return "CLM-IT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    private static ExecuteDisbursementCommand command(UUID eventId, String claimId, String account) {
        return ExecuteDisbursementCommand.ofApprovedClaim(
                eventId, claimId, POLICY_ID, account, Money.of(PAYOUT, "VND"), "PARTIAL", 12);
    }
}
