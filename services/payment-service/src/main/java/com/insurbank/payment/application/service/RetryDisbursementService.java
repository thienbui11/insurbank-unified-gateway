package com.insurbank.payment.application.service;

import com.insurbank.payment.application.command.RetryDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementView;
import com.insurbank.payment.application.port.in.RetryDisbursementResult;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.NotFound;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.Processed;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.Reason;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.Rejected;
import com.insurbank.payment.application.port.in.RetryDisbursementUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankCreditOutcome;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Chi lại một lệnh chi bồi thường đã {@code FAILED}, theo yêu cầu của người duyệt (ADR-0023). Cùng khuôn hai transaction
 * ngắn kẹp lời gọi ngân hàng như {@link ExecuteDisbursementService} (ADR-0007).
 *
 * <pre>
 * 0. (đọc)  Không có lệnh → NotFound. Chưa FAILED → Rejected. Đã có lệnh chi lại → trả lại, không gọi ngân hàng.
 * 1. TX1    INSERT lệnh mới (retry:{id thất bại}) PENDING → PROCESSING. Người khác vừa chèn trước → trả lệnh của họ.
 * 2. ---    Gọi ngân hàng NGOÀI transaction, external_ref = id lệnh MỚI. Không tự gửi lại.
 * 3. TX2    SUCCEEDED / FAILED; timeout → UNKNOWN, chờ đối soát.
 * </pre>
 *
 * <p>Không chi hai lần nhờ hai unique index ở DB, không nhờ bước 0:
 *
 * <ol>
 *   <li>{@code uq_disbursement_idempotency}: một lệnh thất bại chỉ sinh một lệnh chi lại, dù bao nhiêu người cùng bấm;
 *   <li>{@code uq_disbursement_active_per_claim}: hồ sơ còn lệnh chưa thất bại thì không chèn được lệnh nào khác.
 * </ol>
 *
 * <p>{@code FAILED} chỉ được ghi khi chắc chắn tiền chưa đi: ngân hàng từ chối rõ ràng, hoặc đối soát xác nhận ngân hàng
 * không có lệnh và lệnh đã hết hạn. Vì vậy lệnh cũ không thể thành công muộn sau khi đã chi lại.
 */
public class RetryDisbursementService implements RetryDisbursementUseCase {

    private static final Logger log = LoggerFactory.getLogger(RetryDisbursementService.class);

    private final DisbursementPersistencePort disbursements;
    private final BankCreditStep bankCredit;
    private final IdGenerator ids;
    private final TransactionOperations tx;
    private final TransactionOperations readTx;

    public RetryDisbursementService(
            DisbursementPersistencePort disbursements,
            CoreBankPort coreBank,
            IdGenerator ids,
            Clock clock,
            TransactionOperations tx,
            TransactionOperations readTx) {
        this.disbursements = disbursements;
        this.bankCredit = new BankCreditStep(disbursements, coreBank, clock);
        this.ids = ids;
        this.tx = tx;
        this.readTx = readTx;
    }

    @Override
    public RetryDisbursementResult retry(RetryDisbursementCommand command) {
        // Bước 0: hai câu đọc trong một transaction chỉ đọc
        Before before = readTx.execute(s -> look(command.failedDisbursementId()));
        if (before.requested().isEmpty()) {
            return new NotFound();
        }
        Disbursement failed = before.requested().get();
        if (failed.status() != DisbursementStatus.FAILED) {
            return new Rejected(
                    failed.status() == DisbursementStatus.SUCCEEDED
                            ? Reason.CLAIM_ALREADY_PAID
                            : Reason.PAYOUT_IN_PROGRESS);
        }
        // Log của lượt này và lời gọi ngân hàng lần theo được bằng mã hồ sơ, như lần chi đầu
        try (MDC.MDCCloseable ignored = MDC.putCloseable("correlation_id", failed.claimId())) {
            return before.earlierRetry()
                    .map(existing -> replay(failed, existing))
                    .orElseGet(() -> creditAgain(failed, command.requestedBy()));
        }
    }

    private RetryDisbursementResult creditAgain(Disbursement failed, String requestedBy) {
        // Bước 1 (TX1): ghi ý định trước khi chạm vào tiền
        Started started = tx.execute(s -> start(failed, requestedBy));
        if (started.alreadyHandled()) {
            return replay(failed, started.disbursement());
        }
        Disbursement processing = started.disbursement();

        // Bước 2: gọi ngân hàng, không giữ connection DB
        BankCreditOutcome outcome = bankCredit.callBank(processing);

        // Bước 3 (TX2): chốt kết quả
        Disbursement completed = tx.execute(s -> bankCredit.complete(processing, outcome));
        log.info("Chi lại bồi thường xong: disbursementId={}, retryOf={}, claimId={}, status={}",
                completed.id(), completed.retryOf(), completed.claimId(), completed.status());
        return new Processed(DisbursementView.of(completed), false);
    }

    private Before look(UUID failedId) {
        return new Before(
                disbursements.findById(failedId),
                disbursements.findByIdempotencyKey(Disbursement.retryKeyOf(failedId)));
    }

    /** {@code FAILED} là trạng thái cuối nên không cần đọc lại {@code failed} trong TX1. */
    private Started start(Disbursement failed, String requestedBy) {
        Instant now = bankCredit.now();
        Optional<Disbursement> inserted =
                disbursements.insertIfAbsent(failed.retry(ids.newId(), requestedBy, now));
        if (inserted.isEmpty()) {
            // Người khác vừa commit lệnh chi lại cho cùng lệnh thất bại trong lúc câu INSERT chờ
            Disbursement winner = disbursements
                    .findByIdempotencyKey(Disbursement.retryKeyOf(failed.id()))
                    .orElseThrow(() -> new IllegalStateException("Claim " + failed.claimId()
                            + " còn lệnh chi chưa thất bại nhưng không phải lệnh chi lại của " + failed.id()));
            return new Started(winner, true);
        }
        Disbursement processing = disbursements.update(inserted.get().markProcessing(now), DisbursementStatus.PENDING);
        return new Started(processing, false);
    }

    private RetryDisbursementResult replay(Disbursement failed, Disbursement existing) {
        log.info("Lệnh chi {} đã được chi lại bằng lệnh {} ({}), không gọi ngân hàng",
                failed.id(), existing.id(), existing.status());
        return new Processed(DisbursementView.of(existing), true);
    }

    private record Before(Optional<Disbursement> requested, Optional<Disbursement> earlierRetry) {}

    /**
     * Kết quả TX1.
     *
     * @param alreadyHandled {@code true}: đã có lệnh chi lại, {@code disbursement} là lệnh đó và KHÔNG được gọi ngân hàng
     */
    private record Started(Disbursement disbursement, boolean alreadyHandled) {}
}
