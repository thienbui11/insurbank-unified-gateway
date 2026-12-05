package com.insurbank.payment.application.service;

import com.insurbank.payment.application.port.in.ReconcilePaymentsUseCase;
import com.insurbank.payment.application.port.in.ReconciliationSummary;
import com.insurbank.payment.application.port.in.ReconciliationSummary.Outcome;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.DebitInquiry;
import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.LockNotAcquiredException;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort.UnresolvedCursor;
import com.insurbank.payment.domain.model.Payment;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Đối soát payment treo với ngân hàng (ADR-0007, ADR-0012). Với từng payment {@code PROCESSING}/{@code UNKNOWN} đã
 * đứng yên quá {@link ReconciliationSettings#minAge()}:
 *
 * <pre>
 * LOCK   lock:policy:{policyId} (cùng khóa với thu phí). Bận → bỏ qua, lượt sau.
 * (đọc)  Đọc lại payment: đã được chốt ở nơi khác → bỏ qua.
 * ---    Hỏi ngân hàng theo external_ref = payment.id, NGOÀI transaction. Chỉ hỏi, không gửi lại lệnh trừ tiền.
 * TX     Approved → SUCCEEDED + outbox PaymentSucceeded
 *        Declined → FAILED + outbox PaymentFailed
 *        NotFound và đã quá expiresAt + notFoundGrace → FAILED (BANK_NOT_RECEIVED, retryable) + outbox PaymentFailed
 *        InProgress / NotFound chưa quá hạn → giữ nguyên
 * UNLOCK
 * </pre>
 *
 * <p><b>Vì sao "không có lệnh" chưa phải thất bại</b>: pod có thể đã gửi lệnh và lệnh vẫn đang trên đường. Chốt
 * {@code FAILED} lúc đó thì Policy thu lại bằng payment mới, còn lệnh cũ tới nơi sau và trừ thêm lần nữa. Ngân hàng từ
 * chối lệnh quá {@code expiresAt}, nên sau hạn (cộng khoảng lệch đồng hồ) "không có lệnh" nghĩa là không bao giờ có.
 *
 * <p><b>Đúng đắn khi nhiều pod cùng chạy</b> không dựa vào Redis lock: mỗi pod đọc payment kèm {@code version} và
 * cập nhật bằng optimistic lock, nên chỉ một pod chốt được và chỉ một sự kiện được ghi outbox. Pod thua nhận
 * {@link OptimisticLockingFailureException} và bỏ qua. Hỏi ngân hàng hai lần là vô hại vì tra cứu chỉ đọc.
 */
public class ReconcilePaymentsService implements ReconcilePaymentsUseCase {

    /** Ngân hàng không nhận được lệnh trước khi lệnh hết hạn: chắc chắn chưa trừ tiền, thu lại được. */
    static final String BANK_NOT_RECEIVED = "BANK_NOT_RECEIVED";

    private static final Logger log = LoggerFactory.getLogger(ReconcilePaymentsService.class);

    private final PaymentPersistencePort payments;
    private final OutboxPort outbox;
    private final CoreBankPort coreBank;
    private final DistributedLockPort locks;
    private final IdGenerator ids;
    private final Clock clock;
    private final TransactionOperations tx;
    private final TransactionOperations readTx;
    private final ReconciliationSettings settings;

    public ReconcilePaymentsService(
            PaymentPersistencePort payments,
            OutboxPort outbox,
            CoreBankPort coreBank,
            DistributedLockPort locks,
            IdGenerator ids,
            Clock clock,
            TransactionOperations tx,
            TransactionOperations readTx,
            ReconciliationSettings settings) {
        this.payments = payments;
        this.outbox = outbox;
        this.coreBank = coreBank;
        this.locks = locks;
        this.ids = ids;
        this.clock = clock;
        this.tx = tx;
        this.readTx = readTx;
        this.settings = settings;
    }

    @Override
    public ReconciliationSummary reconcileStuckPayments() {
        Instant updatedBefore = clock.instant().minus(settings.minAge());
        List<Outcome> outcomes = new ArrayList<>();
        UnresolvedCursor cursor = UnresolvedCursor.START;
        while (outcomes.size() < settings.maxPerRun()) {
            int limit = Math.min(settings.batchSize(), settings.maxPerRun() - outcomes.size());
            UnresolvedCursor after = cursor;
            List<Payment> page =
                    readTx.execute(s -> payments.findAwaitingReconciliation(updatedBefore, after, limit));
            if (page == null || page.isEmpty()) {
                break;
            }
            for (Payment candidate : page) {
                outcomes.add(reconcileSafely(candidate));
            }
            if (page.size() < limit) {
                break;
            }
            cursor = UnresolvedCursor.after(page.getLast());
        }
        ReconciliationSummary summary = ReconciliationSummary.of(outcomes);
        if (summary.examined() > 0) {
            log.info("Đối soát xong một lượt: {}", summary);
        }
        return summary;
    }

    /** Cô lập lỗi từng payment: một payment lỗi không chặn các payment còn lại trong lượt. */
    private Outcome reconcileSafely(Payment candidate) {
        try {
            return locks.callWithLock(
                    ExecuteAutoDebitService.lockKey(candidate.policyId()),
                    ExecuteAutoDebitService.LOCK_WAIT,
                    () -> reconcile(candidate.id()));
        } catch (LockNotAcquiredException e) {
            log.debug("Hợp đồng {} đang được xử lý, đối soát payment {} ở lượt sau", candidate.policyId(), candidate.id());
            return Outcome.SKIPPED;
        } catch (OptimisticLockingFailureException e) {
            log.info("Payment {} vừa được chốt ở luồng/pod khác, bỏ qua", candidate.id());
            return Outcome.SKIPPED;
        } catch (RuntimeException e) {
            log.warn("Đối soát payment {} lỗi, giữ nguyên trạng thái cho lượt sau: {}", candidate.id(), e.toString());
            return Outcome.ERROR;
        }
    }

    private Outcome reconcile(UUID paymentId) {
        // Đọc lại khi đã giữ lock: bản trong trang có thể đã cũ
        Optional<Payment> fresh = readTx.execute(s -> payments.findById(paymentId));
        if (fresh == null || fresh.isEmpty() || !fresh.get().status().awaitsReconciliation()) {
            return Outcome.SKIPPED;
        }
        Payment current = fresh.get();

        DebitInquiry answer = coreBank.inquire(current.id());
        Instant now = clock.instant();
        return switch (answer) {
            case DebitInquiry.Approved approved -> {
                tx.execute(s -> {
                    Payment saved =
                            payments.update(current.markSucceeded(approved.bankReference(), now), current.status());
                    outbox.append(saved.succeededEvent(ids.newId(), now));
                    return saved;
                });
                log.info("Đối soát: payment {} {} → SUCCEEDED (ngân hàng đã trừ tiền, ref {})",
                        current.id(), current.status(), approved.bankReference());
                yield Outcome.SUCCEEDED;
            }
            case DebitInquiry.Declined declined ->
                    fail(current, declined.code(), declined.message(), declined.retryable(), now);
            case DebitInquiry.InProgress inProgress -> {
                log.debug("Đối soát: payment {} ngân hàng đang xử lý, hỏi lại lượt sau", current.id());
                yield Outcome.UNRESOLVED;
            }
            case DebitInquiry.NotFound notFound -> {
                Instant certainAfter = current.debitInstructionExpiresAt().plus(settings.notFoundGrace());
                if (now.isBefore(certainAfter)) {
                    // Lệnh có thể vẫn đang trên đường tới ngân hàng: chưa được kết luận
                    log.debug("Đối soát: ngân hàng chưa có lệnh {}, chờ tới {} mới kết luận", current.id(), certainAfter);
                    yield Outcome.UNRESOLVED;
                }
                yield fail(current, BANK_NOT_RECEIVED,
                        "Ngân hàng không nhận được lệnh trước hạn " + current.debitInstructionExpiresAt(), true, now);
            }
        };
    }

    private Outcome fail(Payment current, String code, String message, boolean retryable, Instant now) {
        tx.execute(s -> {
            Payment saved = payments.update(current.markFailed(code, message, now), current.status());
            outbox.append(saved.failedEvent(ids.newId(), now, retryable));
            return saved;
        });
        log.info("Đối soát: payment {} {} → FAILED ({}, retryable={})", current.id(), current.status(), code, retryable);
        return Outcome.FAILED;
    }
}
