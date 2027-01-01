package com.insurbank.payment.application.service;

import com.insurbank.payment.application.port.in.ReconcileDisbursementsUseCase;
import com.insurbank.payment.application.port.in.ReconciliationSummary;
import com.insurbank.payment.application.port.in.ReconciliationSummary.Outcome;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.CreditInquiry;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort.UnresolvedCursor;
import com.insurbank.payment.domain.model.Disbursement;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Đối soát lệnh chi bồi thường treo với ngân hàng (ADR-0012, thiết kế tuần 9 mục 6). Cùng khuôn với
 * {@link ReconcilePaymentsService}, với từng lệnh chi {@code PROCESSING}/{@code UNKNOWN} đã đứng yên quá
 * {@link ReconciliationSettings#minAge()}:
 *
 * <pre>
 * (đọc)  Đọc lại lệnh chi: đã được chốt ở nơi khác → bỏ qua.
 * ---    Hỏi ngân hàng theo external_ref = disbursement.id, NGOÀI transaction. Chỉ hỏi, không gửi lại lệnh chi.
 * TX     Credited → SUCCEEDED
 *        Declined → FAILED (mã lỗi của ngân hàng)
 *        NotFound và đã quá expiresAt + notFoundGrace → FAILED (BANK_NOT_RECEIVED)
 *        InProgress / NotFound chưa quá hạn → giữ nguyên
 * </pre>
 *
 * <p><b>Khác đối soát payment</b>:
 *
 * <ul>
 *   <li>Không Redis lock: luồng chi không dùng lock (chống chi trùng bằng inbox, unique key và ngân hàng idempotent),
 *       nên không có gì để phối hợp. Nhiều pod cùng chạy vẫn chỉ một pod chốt được nhờ optimistic lock theo
 *       {@code version}; pod thua nhận {@link OptimisticLockingFailureException} và bỏ qua.
 *   <li>Không ghi outbox: chưa có sự kiện {@code ClaimPaid} (ngoài phạm vi tuần 9).
 *   <li>{@code FAILED} không kéo theo chi lại tự động: chi lại là thủ tục có người duyệt.
 * </ul>
 *
 * <p><b>Vì sao "không có lệnh" chưa phải thất bại</b>: lệnh có thể vẫn đang trên đường tới ngân hàng. Ngân hàng từ
 * chối lệnh quá {@code expiresAt}, nên sau hạn (cộng khoảng lệch đồng hồ) "không có lệnh" nghĩa là không bao giờ có:
 * chắc chắn chưa chi tiền.
 */
public class ReconcileDisbursementsService implements ReconcileDisbursementsUseCase {

    /** Ngân hàng không nhận được lệnh chi trước khi lệnh hết hạn: chắc chắn chưa chi tiền. */
    static final String BANK_NOT_RECEIVED = "BANK_NOT_RECEIVED";

    private static final Logger log = LoggerFactory.getLogger(ReconcileDisbursementsService.class);

    private final DisbursementPersistencePort disbursements;
    private final CoreBankPort coreBank;
    private final Clock clock;
    private final TransactionOperations tx;
    private final TransactionOperations readTx;
    private final ReconciliationSettings settings;

    public ReconcileDisbursementsService(
            DisbursementPersistencePort disbursements,
            CoreBankPort coreBank,
            Clock clock,
            TransactionOperations tx,
            TransactionOperations readTx,
            ReconciliationSettings settings) {
        this.disbursements = disbursements;
        this.coreBank = coreBank;
        this.clock = clock;
        this.tx = tx;
        this.readTx = readTx;
        this.settings = settings;
    }

    @Override
    public ReconciliationSummary reconcileStuckDisbursements() {
        Instant updatedBefore = clock.instant().minus(settings.minAge());
        List<Outcome> outcomes = new ArrayList<>();
        UnresolvedCursor cursor = UnresolvedCursor.START;
        while (outcomes.size() < settings.maxPerRun()) {
            int limit = Math.min(settings.batchSize(), settings.maxPerRun() - outcomes.size());
            UnresolvedCursor after = cursor;
            List<Disbursement> page =
                    readTx.execute(s -> disbursements.findAwaitingReconciliation(updatedBefore, after, limit));
            if (page == null || page.isEmpty()) {
                break;
            }
            for (Disbursement candidate : page) {
                outcomes.add(reconcileSafely(candidate.id()));
            }
            if (page.size() < limit) {
                break;
            }
            cursor = UnresolvedCursor.after(page.getLast());
        }
        ReconciliationSummary summary = ReconciliationSummary.of(outcomes);
        if (summary.examined() > 0) {
            log.info("Đối soát lệnh chi xong một lượt: {}", summary);
        }
        return summary;
    }

    /** Cô lập lỗi từng lệnh chi: một lệnh lỗi không chặn các lệnh còn lại trong lượt. */
    private Outcome reconcileSafely(UUID disbursementId) {
        try {
            return reconcile(disbursementId);
        } catch (OptimisticLockingFailureException e) {
            log.info("Lệnh chi {} vừa được chốt ở luồng/pod khác, bỏ qua", disbursementId);
            return Outcome.SKIPPED;
        } catch (RuntimeException e) {
            log.warn("Đối soát lệnh chi {} lỗi, giữ nguyên trạng thái cho lượt sau: {}", disbursementId, e.toString());
            return Outcome.ERROR;
        }
    }

    private Outcome reconcile(UUID disbursementId) {
        // Đọc lại: bản trong trang có thể đã được pod khác chốt
        Optional<Disbursement> fresh = readTx.execute(s -> disbursements.findById(disbursementId));
        if (fresh == null || fresh.isEmpty() || !fresh.get().status().awaitsReconciliation()) {
            return Outcome.SKIPPED;
        }
        Disbursement current = fresh.get();
        // Cùng mã với lần chi đầu (ClaimApprovedConsumer): tìm log theo hồ sơ là thấy cả lượt đối soát
        try (MDC.MDCCloseable ignored = MDC.putCloseable("correlation_id", current.claimId())) {
            return settle(current);
        }
    }

    private Outcome settle(Disbursement current) {
        CreditInquiry answer = coreBank.inquireCredit(current.id());
        // Cùng độ chính xác với TIMESTAMPTZ như lúc chi (ExecuteDisbursementService)
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        return switch (answer) {
            case CreditInquiry.Credited credited -> {
                Disbursement succeeded = current.markSucceeded(credited.bankReference(), now);
                tx.execute(s -> disbursements.update(succeeded, current.status()));
                log.info("Đối soát: lệnh chi {} (claim {}) {} → SUCCEEDED (ngân hàng đã ghi có, ref {})",
                        current.id(), current.claimId(), current.status(), credited.bankReference());
                yield Outcome.SUCCEEDED;
            }
            case CreditInquiry.Declined declined -> fail(current, declined.code(), declined.message(), now);
            case CreditInquiry.InProgress inProgress -> {
                log.debug("Đối soát: lệnh chi {} ngân hàng đang xử lý, hỏi lại lượt sau", current.id());
                yield Outcome.UNRESOLVED;
            }
            case CreditInquiry.NotFound notFound -> {
                Instant certainAfter = current.creditInstructionExpiresAt().plus(settings.notFoundGrace());
                if (now.isBefore(certainAfter)) {
                    // Lệnh có thể vẫn đang trên đường tới ngân hàng: chưa được kết luận
                    log.debug("Đối soát: ngân hàng chưa có lệnh chi {}, chờ tới {} mới kết luận",
                            current.id(), certainAfter);
                    yield Outcome.UNRESOLVED;
                }
                yield fail(current, BANK_NOT_RECEIVED,
                        "Ngân hàng không nhận được lệnh chi trước hạn " + current.creditInstructionExpiresAt(), now);
            }
        };
    }

    private Outcome fail(Disbursement current, String code, String message, Instant now) {
        tx.execute(s -> disbursements.update(current.markFailed(code, message, now), current.status()));
        log.info("Đối soát: lệnh chi {} (claim {}) {} → FAILED ({})",
                current.id(), current.claimId(), current.status(), code);
        return Outcome.FAILED;
    }
}
