package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.command.RetryDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementResult;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
import com.insurbank.payment.application.port.in.ReconcileDisbursementsUseCase;
import com.insurbank.payment.application.port.in.RetryDisbursementResult;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.Processed;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.Reason;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.Rejected;
import com.insurbank.payment.application.port.in.RetryDisbursementUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.support.AbstractPaymentIT;
import java.time.Duration;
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

/** Chi lại lệnh chi bồi thường thất bại với PostgreSQL và ngân hàng giả lập thật (ADR-0023). */
class RetryDisbursementIT extends AbstractPaymentIT {

    /** Spy trên bean thật như {@link DisbursementReconciliationIT}: chỉ chen lỗi khi test cần. */
    @MockitoSpyBean
    private CoreBankPort coreBank;

    @Autowired
    private ExecuteDisbursementUseCase disburse;

    @Autowired
    private RetryDisbursementUseCase retry;

    @Autowired
    private ReconcileDisbursementsUseCase reconciliation;

    @Test
    @DisplayName("50 người cùng bấm chi lại một khoản: một lệnh mới, ngân hàng ghi có một lần, không ai nhận lỗi")
    void shouldCreditOnceWhenFiftyPeopleRetryTogether() throws Exception {
        String account = openAccount("500000", "FROZEN");
        DisbursementResult failed = disburse.execute(approved(UUID.randomUUID(), claimId(), account));
        assertThat(failed.status()).isEqualTo(DisbursementStatus.FAILED);
        unfreeze(account);

        List<Processed> results = retryTogether(failed.disbursementId(), 50);

        assertThat(results).hasSize(50);
        UUID retryId = results.getFirst().disbursement().id();
        assertThat(results).extracting(r -> r.disbursement().id()).containsOnly(retryId);
        assertThat(results).filteredOn(r -> !r.replayed()).as("chỉ một người thật sự chi").hasSize(1);
        assertThat(retryId).isNotEqualTo(failed.disbursementId());
        assertThat(statusOf(retryId)).isEqualTo("SUCCEEDED");
        assertThat(statusOf(failed.disbursementId())).as("lệnh cũ giữ nguyên").isEqualTo("FAILED");
        assertThat(balanceOf(account)).as("số dư tăng đúng một lần").isEqualByComparingTo("8500000");
        assertThat(ledgerCredits(account)).isEqualTo(1);
        verify(coreBank, times(2)).credit(any()); // lần đầu bị từ chối + đúng một lần chi lại
    }

    @Test
    @DisplayName("Chi lại mất phản hồi: UNKNOWN, không ai chi lại tiếp được, đối soát chốt SUCCEEDED, tiền vào một lần")
    void shouldSettleLostRetryResponseByReconciliation() {
        String account = openAccount("0", "FROZEN");
        DisbursementResult failed = disburse.execute(approved(UUID.randomUUID(), claimId(), account));
        unfreeze(account);
        // Ngân hàng cộng tiền thật, rồi phản hồi bị mất trên đường về
        doAnswer(inv -> {
            inv.callRealMethod();
            throw new QueryTimeoutException("core bank response lost");
        }).when(coreBank).credit(any());

        Processed unknown = (Processed) retry(failed.disbursementId());

        assertThat(unknown.disbursement().status()).isEqualTo(DisbursementStatus.UNKNOWN);
        assertThat(unknown.responseStatus()).isEqualTo(202);
        doCallRealMethod().when(coreBank).credit(any());
        UUID retryId = unknown.disbursement().id();
        assertThat(retry(retryId)).as("có thể tiền đã đi").isEqualTo(new Rejected(Reason.PAYOUT_IN_PROGRESS));
        assertThat(((Processed) retry(failed.disbursementId())).disbursement().id()).isEqualTo(retryId);

        age(retryId, Duration.ofMinutes(10));
        reconciliation.reconcileStuckDisbursements();

        assertThat(statusOf(retryId)).isEqualTo("SUCCEEDED");
        assertThat(retry(retryId)).isEqualTo(new Rejected(Reason.CLAIM_ALREADY_PAID));
        assertThat(balanceOf(account)).isEqualByComparingTo("8000000");
        assertThat(ledgerCredits(account)).isEqualTo(1);
    }

    @Test
    @DisplayName("Policy phát lại ClaimApproved sau khi chi lại thành công (cùng và khác eventId): không chi thêm")
    void shouldNotPayAgainWhenApprovalIsRedeliveredAfterRetry() {
        String account = openAccount("0", "FROZEN");
        String claimId = claimId();
        UUID eventId = UUID.randomUUID();
        ExecuteDisbursementCommand approval = approved(eventId, claimId, account);
        DisbursementResult failed = disburse.execute(approval);
        unfreeze(account);
        assertThat(((Processed) retry(failed.disbursementId())).disbursement().status())
                .isEqualTo(DisbursementStatus.SUCCEEDED);

        // Đúng nội dung cũ, như Kafka giao lại: khác policyId thì đi nhánh "dữ liệu lệch", không phải nhánh cần kiểm
        DisbursementResult sameEvent = disburse.execute(approval);
        DisbursementResult otherEvent =
                disburse.execute(new ExecuteDisbursementCommand(UUID.randomUUID(), approval.payout()));

        assertThat(List.of(sameEvent, otherEvent)).allSatisfy(r -> {
            assertThat(r.replayed()).isTrue();
            assertThat(r.disbursementId()).isEqualTo(failed.disbursementId());
        });
        assertThat(count("SELECT count(*) FROM payment.disbursement WHERE claim_id = ?", claimId)).isEqualTo(2);
        assertThat(balanceOf(account)).isEqualByComparingTo("8000000");
        assertThat(ledgerCredits(account)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ hỗ trợ

    private RetryDisbursementResult retry(UUID id) {
        return retry.retry(new RetryDisbursementCommand(id, "reviewer-it"));
    }

    private List<Processed> retryTogether(UUID failedId, int people) throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<RetryDisbursementResult>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(people)) {
            for (int i = 0; i < people; i++) {
                RetryDisbursementCommand command = new RetryDisbursementCommand(failedId, "reviewer-" + i);
                futures.add(pool.submit(() -> {
                    start.await();
                    return retry.retry(command);
                }));
            }
            start.countDown();
            List<Processed> results = new ArrayList<>();
            for (Future<RetryDisbursementResult> f : futures) {
                results.add((Processed) f.get(60, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private void unfreeze(String account) {
        assertThat(jdbc.update("UPDATE mock_core_bank.account SET status = 'ACTIVE' WHERE account_ref = ?", account))
                .isEqualTo(1);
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

    private int ledgerCredits(String account) {
        return count(
                "SELECT count(*) FROM mock_core_bank.ledger_entry le"
                        + " JOIN mock_core_bank.account a ON a.id = le.account_id"
                        + " WHERE a.account_ref = ? AND le.direction = 'C' AND le.category = 'CLAIM_PAYOUT'",
                account);
    }

    private static String claimId() {
        return "CLM-IT-RT-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
    }

    private static ExecuteDisbursementCommand approved(UUID eventId, String claimId, String account) {
        return ExecuteDisbursementCommand.ofApprovedClaim(
                eventId, claimId, UUID.randomUUID(), account, Money.of("8000000", "VND"), "APPROVE", 8);
    }
}
