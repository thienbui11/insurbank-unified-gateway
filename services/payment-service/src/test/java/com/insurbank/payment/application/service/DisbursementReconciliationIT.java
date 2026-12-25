package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementResult;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
import com.insurbank.payment.application.port.in.ReconcileDisbursementsUseCase;
import com.insurbank.payment.application.port.in.ReconciliationSummary;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankCreditOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.CreditInstruction;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.domain.model.ClaimPayout;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.support.AbstractPaymentIT;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Đối soát lệnh chi bồi thường với PostgreSQL và ngân hàng giả lập thật (ADR-0012, thiết kế tuần 9 mục 6). Mỗi test
 * chỉ kiểm tra lệnh chi của chính nó: lượt đối soát quét cả lệnh treo do test khác để lại.
 */
class DisbursementReconciliationIT extends AbstractPaymentIT {

    private static final String PAYOUT = "8000000";

    /** Spy trên bean thật (MockCoreBankAdapter đã được đo): chỉ chen lỗi khi test cần, còn lại như ngân hàng giả lập. */
    @MockitoSpyBean
    private CoreBankPort coreBank;

    @Autowired
    private ExecuteDisbursementUseCase disburse;

    @Autowired
    private ReconcileDisbursementsUseCase reconciliation;

    @Autowired
    private DisbursementPersistencePort disbursements;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private PlatformTransactionManager txManager;

    @Test
    @DisplayName("Ngân hàng đã ghi có nhưng mất phản hồi → UNKNOWN; 8 pod cùng đối soát: chốt SUCCEEDED đúng 1 lần,"
            + " tiền vào đúng 1 lần")
    void lostCreditResponseIsReconciledToSucceededExactlyOnce() throws Exception {
        String account = openAccount("1000000", "ACTIVE");
        // Ngân hàng cộng tiền thật, rồi phản hồi bị mất trên đường về
        doAnswer(inv -> {
            inv.callRealMethod();
            throw new QueryTimeoutException("core bank response lost");
        }).when(coreBank).credit(any());
        DisbursementResult first = disburse.execute(command(account));
        assertThat(first.status()).isEqualTo(DisbursementStatus.UNKNOWN);
        assertThat(balanceOf(account)).as("tiền đã vào tài khoản dù Payment chưa biết").isEqualByComparingTo("9000000");
        age(first.disbursementId(), Duration.ofMinutes(10));

        int pods = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ReconciliationSummary>> runs = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(pods)) {
            for (int i = 0; i < pods; i++) {
                runs.add(pool.submit(() -> {
                    start.await();
                    return reconciliation.reconcileStuckDisbursements();
                }));
            }
            start.countDown();
            for (Future<ReconciliationSummary> run : runs) {
                run.get(60, TimeUnit.SECONDS);
            }
        }

        assertThat(statusOf(first.disbursementId())).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject(
                        "SELECT d.bank_reference = r.bank_reference FROM payment.disbursement d"
                                + " JOIN mock_core_bank.credit_request r ON r.external_ref = d.id WHERE d.id = ?",
                        Boolean.class,
                        first.disbursementId()))
                .as("bank_reference lấy từ ngân hàng")
                .isTrue();
        assertThat(history(first.disbursementId()))
                .as("8 pod nhưng chỉ một lần chuyển UNKNOWN → SUCCEEDED")
                .containsExactly("null>PENDING", "PENDING>PROCESSING", "PROCESSING>UNKNOWN", "UNKNOWN>SUCCEEDED");
        assertThat(balanceOf(account)).as("đối soát không chi thêm").isEqualByComparingTo("9000000");
        assertThat(ledgerCredits(account)).isEqualTo(1);
        verify(coreBank, times(1)).credit(any());
    }

    @Test
    @DisplayName("Pod chết trước khi gọi ngân hàng: lệnh hết hạn → FAILED BANK_NOT_RECEIVED; lệnh đến trễ bị từ chối")
    void processingNeverSentFailsAfterExpiryAndLateInstructionIsRejected() {
        String account = openAccount("0", "ACTIVE");
        Disbursement stuck = stuckProcessing(account, Duration.ofHours(1));

        reconciliation.reconcileStuckDisbursements();

        assertThat(jdbc.queryForMap(
                        "SELECT status, failure_code, completed_at IS NOT NULL AS completed FROM payment.disbursement"
                                + " WHERE id = ?",
                        stuck.id()))
                .containsEntry("status", "FAILED")
                .containsEntry("failure_code", ReconcileDisbursementsService.BANK_NOT_RECEIVED)
                .containsEntry("completed", true);

        // Lệnh cũ "đi lạc" giờ mới tới ngân hàng: phải bị từ chối, nếu không lệnh chi FAILED vẫn chi tiền
        BankCreditOutcome late = coreBank.credit(new CreditInstruction(
                stuck.id(), account, Money.of(PAYOUT, "VND"), stuck.creditInstructionExpiresAt()));
        assertThat(late).isInstanceOfSatisfying(
                BankCreditOutcome.Declined.class, d -> assertThat(d.code()).isEqualTo("INSTRUCTION_EXPIRED"));
        assertThat(balanceOf(account)).isEqualByComparingTo("0");
        assertThat(ledgerCredits(account)).isZero();
    }

    @Test
    @DisplayName("PROCESSING mới vài phút, ngân hàng chưa có lệnh: chưa được kết luận, giữ nguyên")
    void recentProcessingWithoutBankRecordIsLeftAlone() {
        String account = openAccount("0", "ACTIVE");
        // Quá min-age (2 phút) nhưng chưa quá hạn lệnh + grace (2 + 5 phút)
        Disbursement stuck = stuckProcessing(account, Duration.ofMinutes(4));

        reconciliation.reconcileStuckDisbursements();

        assertThat(statusOf(stuck.id())).isEqualTo("PROCESSING");
        verify(coreBank).inquireCredit(stuck.id());
        verify(coreBank, never()).credit(any());
    }

    // ------------------------------------------------------------------ hỗ trợ

    /** Lệnh chi PROCESSING tạo cách đây {@code age}, chưa từng gửi ngân hàng (pod chết ngay sau TX1). */
    private Disbursement stuckProcessing(String account, Duration age) {
        Instant at = Instant.now().minus(age).truncatedTo(ChronoUnit.MICROS);
        ClaimPayout payout = new ClaimPayout(claimId(), UUID.randomUUID(), account, Money.of(PAYOUT, "VND"));
        Disbursement pending = Disbursement.initiate(ids.newId(), payout, UUID.randomUUID(), at);
        return new TransactionTemplate(txManager).execute(s -> {
            Disbursement saved = disbursements.insertIfAbsent(pending).orElseThrow();
            return disbursements.update(saved.markProcessing(at), DisbursementStatus.PENDING);
        });
    }

    /** Đẩy lùi thời điểm như thể lệnh chi đã treo từ {@code age} trước. */
    private void age(UUID disbursementId, Duration age) {
        jdbc.update(
                "UPDATE payment.disbursement SET created_at = created_at - make_interval(secs => ?),"
                        + " updated_at = updated_at - make_interval(secs => ?) WHERE id = ?",
                age.toSeconds(),
                age.toSeconds(),
                disbursementId);
    }

    private String statusOf(UUID disbursementId) {
        return jdbc.queryForObject(
                "SELECT status FROM payment.disbursement WHERE id = ?", String.class, disbursementId);
    }

    private List<String> history(UUID disbursementId) {
        return jdbc.queryForList(
                "SELECT coalesce(from_status, 'null') || '>' || to_status FROM payment.disbursement_status_history"
                        + " WHERE disbursement_id = ? ORDER BY id",
                String.class,
                disbursementId);
    }

    private int ledgerCredits(String account) {
        return count(
                "SELECT count(*) FROM mock_core_bank.ledger_entry le"
                        + " JOIN mock_core_bank.account a ON a.id = le.account_id"
                        + " WHERE a.account_ref = ? AND le.direction = 'C' AND le.category = 'CLAIM_PAYOUT'",
                account);
    }

    private static String claimId() {
        return "CLM-IT-RC-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    private static ExecuteDisbursementCommand command(String account) {
        return ExecuteDisbursementCommand.ofApprovedClaim(
                UUID.randomUUID(), claimId(), UUID.randomUUID(), account, Money.of(PAYOUT, "VND"), "APPROVE", 8);
    }
}
