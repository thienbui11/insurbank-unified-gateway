package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.in.AutoDebitResult;
import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.application.port.in.ReconcilePaymentsUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankDebitOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.DebitInstruction;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.domain.model.PaymentStatus;
import com.insurbank.payment.support.AbstractPaymentIT;
import java.time.Duration;
import java.time.Instant;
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
 * Đối soát với PostgreSQL, Redis và ngân hàng giả lập thật (ADR-0012). Mỗi test chỉ kiểm tra payment của chính nó:
 * lượt đối soát quét cả payment treo do test khác để lại.
 */
class PaymentReconciliationIT extends AbstractPaymentIT {

    private static final String PREMIUM = "250000";

    /** Spy trên bean thật (MockCoreBankAdapter đã được đo): chỉ chen lỗi khi test cần, còn lại như ngân hàng giả lập. */
    @MockitoSpyBean
    private CoreBankPort coreBank;

    @Autowired
    private ExecuteAutoDebitUseCase autoDebit;

    @Autowired
    private ReconcilePaymentsUseCase reconciliation;

    @Autowired
    private PaymentPersistencePort payments;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private PlatformTransactionManager txManager;

    @Test
    @DisplayName("Ngân hàng đã trừ nhưng mất phản hồi → UNKNOWN; 8 pod cùng đối soát: đúng 1 lần chốt SUCCEEDED, 1 sự kiện")
    void lostBankResponseIsReconciledToSucceededExactlyOnce() throws Exception {
        String account = openAccount("1000000", "ACTIVE");
        // Ngân hàng trừ tiền thật, rồi phản hồi bị mất trên đường về
        doAnswer(inv -> {
            inv.callRealMethod();
            throw new QueryTimeoutException("core bank response lost");
        }).when(coreBank).debit(any());
        UUID scheduleId = UUID.randomUUID();
        AutoDebitResult first = autoDebit.execute(command(scheduleId, 1, account));
        assertThat(first.status()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(balanceOf(account)).as("tiền đã bị trừ dù Payment chưa biết").isEqualByComparingTo("750000");
        age(first.paymentId(), Duration.ofMinutes(10));

        int pods = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> runs = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(pods)) {
            for (int i = 0; i < pods; i++) {
                runs.add(pool.submit(() -> {
                    start.await();
                    return reconciliation.reconcileStuckPayments();
                }));
            }
            start.countDown();
            for (Future<?> run : runs) {
                run.get(60, TimeUnit.SECONDS);
            }
        }

        assertThat(statusOf(first.paymentId())).isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject(
                        "SELECT p.bank_reference = r.bank_reference FROM payment.payment p"
                                + " JOIN mock_core_bank.debit_request r ON r.external_ref = p.id WHERE p.id = ?",
                        Boolean.class,
                        first.paymentId()))
                .as("bank_reference lấy từ ngân hàng")
                .isTrue();
        assertThat(history(first.paymentId()))
                .containsExactly("null>PENDING", "PENDING>PROCESSING", "PROCESSING>UNKNOWN", "UNKNOWN>SUCCEEDED");
        assertThat(outboxEvents(first.paymentId())).containsExactly("PaymentSucceeded");
        assertThat(balanceOf(account)).as("đối soát không trừ thêm").isEqualByComparingTo("750000");
        verify(coreBank, times(1)).debit(any());
    }

    @Test
    @DisplayName("Pod chết trước khi gọi ngân hàng: lệnh hết hạn → FAILED; lệnh đến trễ bị từ chối; lần thu mới trừ đúng 1 lần")
    void processingNeverSentFailsAfterExpiryAndLateInstructionIsRejected() {
        String account = openAccount("1000000", "ACTIVE");
        Payment stuck = stuckProcessing(account, Duration.ofHours(1));

        reconciliation.reconcileStuckPayments();

        assertThat(statusOf(stuck.id())).isEqualTo("FAILED");
        assertThat(jdbc.queryForMap(
                        "SELECT failure_code, completed_at IS NOT NULL AS completed FROM payment.payment WHERE id = ?",
                        stuck.id()))
                .containsEntry("failure_code", ReconcilePaymentsService.BANK_NOT_RECEIVED)
                .containsEntry("completed", true);
        assertThat(jdbc.queryForObject(
                        "SELECT payload ->> 'retryable' FROM payment.outbox_event WHERE payload ->> 'paymentId' = ?",
                        String.class,
                        stuck.id().toString()))
                .as("Policy được phép thu lại")
                .isEqualTo("true");

        // Lệnh cũ "đi lạc" giờ mới tới ngân hàng: phải bị từ chối, nếu không Policy thu lại sẽ thành trừ hai lần
        BankDebitOutcome late = coreBank.debit(new DebitInstruction(
                stuck.id(), account, Money.of(PREMIUM, "VND"), stuck.debitInstructionExpiresAt()));
        assertThat(late).isInstanceOfSatisfying(
                BankDebitOutcome.Declined.class, d -> assertThat(d.code()).isEqualTo("INSTRUCTION_EXPIRED"));
        assertThat(balanceOf(account)).isEqualByComparingTo("1000000");

        // FAILED ra khỏi partial unique index: lần thu tiếp theo của kỳ phí tạo được payment mới và trừ đúng một lần
        AutoDebitResult retry = autoDebit.execute(command(stuck.premiumScheduleId(), 2, account));
        assertThat(retry.status()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(balanceOf(account)).isEqualByComparingTo("750000");
    }

    @Test
    @DisplayName("PROCESSING mới vài phút, ngân hàng chưa có lệnh: chưa được kết luận, giữ nguyên")
    void recentProcessingWithoutBankRecordIsLeftAlone() {
        String account = openAccount("1000000", "ACTIVE");
        // Quá min-age (2 phút) nhưng chưa quá hạn lệnh + grace (2 + 5 phút)
        Payment stuck = stuckProcessing(account, Duration.ofMinutes(4));

        reconciliation.reconcileStuckPayments();

        assertThat(statusOf(stuck.id())).isEqualTo("PROCESSING");
        assertThat(outboxEvents(stuck.id())).isEmpty();
        verify(coreBank).inquire(stuck.id());
    }

    // ------------------------------------------------------------------ hỗ trợ

    /** Payment PROCESSING tạo cách đây {@code age}, chưa từng gửi ngân hàng (pod chết ngay sau TX1). */
    private Payment stuckProcessing(String account, Duration age) {
        Instant at = Instant.now().minus(age);
        UUID scheduleId = UUID.randomUUID();
        Payment pending = Payment.initiate(
                ids.newId(),
                new InstallmentCharge(UUID.randomUUID(), scheduleId, 1, "CUS-IT", account, Money.of(PREMIUM, "VND")),
                PaymentChannel.AUTO_DEBIT,
                "autodebit:" + scheduleId + ":1",
                at);
        return new TransactionTemplate(txManager).execute(s -> {
            Payment saved = payments.insert(pending);
            return payments.update(saved.markProcessing(at), PaymentStatus.PENDING);
        });
    }

    /** Đẩy lùi thời điểm như thể payment đã treo từ {@code age} trước. */
    private void age(UUID paymentId, Duration age) {
        jdbc.update(
                "UPDATE payment.payment SET created_at = created_at - make_interval(secs => ?),"
                        + " updated_at = updated_at - make_interval(secs => ?) WHERE id = ?",
                age.toSeconds(),
                age.toSeconds(),
                paymentId);
    }

    private static ExecuteAutoDebitCommand command(UUID scheduleId, int attempt, String accountRef) {
        return ExecuteAutoDebitCommand.of(
                UUID.randomUUID(),
                UUID.randomUUID(),
                scheduleId,
                1,
                attempt,
                "CUS-IT",
                accountRef,
                Money.of(PREMIUM, "VND"));
    }

    private String statusOf(UUID paymentId) {
        return jdbc.queryForObject("SELECT status FROM payment.payment WHERE id = ?", String.class, paymentId);
    }

    private List<String> outboxEvents(UUID paymentId) {
        return jdbc.queryForList(
                "SELECT event_type FROM payment.outbox_event WHERE payload ->> 'paymentId' = ? ORDER BY created_at",
                String.class,
                paymentId.toString());
    }

    private List<String> history(UUID paymentId) {
        return jdbc.queryForList(
                """
                SELECT coalesce(from_status, 'null') || '>' || to_status
                FROM payment.payment_status_history WHERE payment_id = ? ORDER BY id
                """,
                String.class,
                paymentId);
    }
}
