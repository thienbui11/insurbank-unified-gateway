package com.insurbank.payment.application.service;

import com.insurbank.payment.application.command.CreateManualPaymentCommand;
import com.insurbank.payment.application.port.in.CreateManualPaymentUseCase;
import com.insurbank.payment.application.port.in.ManualPaymentResult;
import com.insurbank.payment.application.port.in.PaymentView;
import com.insurbank.payment.application.port.in.Rejection;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankDebitOutcome;
import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.IdempotencyPort;
import com.insurbank.payment.application.port.out.IdempotencyPort.Claim;
import com.insurbank.payment.application.port.out.IdempotencyPort.IdempotencyKey;
import com.insurbank.payment.application.port.out.IdempotencyPort.StoredResponse;
import com.insurbank.payment.application.port.out.LockNotAcquiredException;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.domain.exception.ActivePaymentAlreadyExistsException;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Thu một kỳ phí qua API, kênh {@code MANUAL_API} (ADR-0013, ADR-0006, ADR-0007).
 *
 * <pre>
 * 0. TX     Claim (clientId, Idempotency-Key): mới → xử lý; COMPLETED → trả lại; IN_PROGRESS → 409; khác nội dung → 422.
 *           Commit ngay để request song song cùng khóa thấy được.
 * 1. (đọc)  Payment của chính request này đã tồn tại (lần trước lỗi sau TX1)? → trả theo trạng thái hiện tại.
 * 2. (đọc)  Chọn nguồn: payment mới nhất của kỳ. Không có → 422; SUCCEEDED → 409; đang thu (Q1) → 409;
 *           FAILED → lấy InstallmentCharge của nó, đối chiếu số tiền client gửi.
 *    LOCK   lock:policy:{policyId}. Bận → nhả khóa idempotency, 409 + Retry-After.
 * 3. TX1    INSERT payment MANUAL_API PENDING → PROCESSING. Trùng partial unique index → auto-debit vừa chen vào → 409.
 * 4. ---    Gọi ngân hàng NGOÀI transaction (BankDebitStep, dùng chung với auto-debit).
 * 5. TX2    Kết quả + outbox + idempotency COMPLETED trong MỘT commit.
 *    UNLOCK
 * </pre>
 *
 * <p><b>Vì sao idempotency ở use case, không ở filter HTTP</b>: ADR-0007 yêu cầu đánh dấu {@code COMPLETED} cùng commit
 * với kết quả trừ tiền; filter chạy ngoài transaction của use case nên luôn có khe hở giữa hai commit.
 *
 * <p><b>Lỗi không lường trước</b>: khóa idempotency bị xóa để client gửi lại (ADR-0006, 5xx). An toàn vì
 * {@code payment.idempotency_key} của request là cố định: lần gửi lại đi vào bước 1 và trả payment đã tạo, không trừ
 * tiền lần nữa. Nếu chưa tạo payment thì lần gửi lại xử lý như mới.
 */
public class CreateManualPaymentService implements CreateManualPaymentUseCase {

    private static final Logger log = LoggerFactory.getLogger(CreateManualPaymentService.class);

    private final PaymentPersistencePort payments;
    private final IdempotencyPort idempotency;
    private final DistributedLockPort locks;
    private final IdGenerator ids;
    private final Clock clock;
    private final TransactionOperations tx;
    private final TransactionOperations readTx;
    private final BankDebitStep bankStep;

    public CreateManualPaymentService(
            PaymentPersistencePort payments,
            OutboxPort outbox,
            IdempotencyPort idempotency,
            CoreBankPort coreBank,
            DistributedLockPort locks,
            IdGenerator ids,
            Clock clock,
            TransactionOperations tx,
            TransactionOperations readTx) {
        this.payments = payments;
        this.idempotency = idempotency;
        this.locks = locks;
        this.ids = ids;
        this.clock = clock;
        this.tx = tx;
        this.readTx = readTx;
        this.bankStep = new BankDebitStep(payments, outbox, coreBank, ids, clock);
    }

    @Override
    public ManualPaymentResult create(CreateManualPaymentCommand command) {
        IdempotencyKey key = new IdempotencyKey(command.clientId(), command.idempotencyKey());
        Claim claim = tx.execute(s -> idempotency.claim(key, command.requestHash(), clock.instant()));
        switch (claim) {
            case Claim.RequestMismatch mismatch -> {
                return new ManualPaymentResult.KeyReused();
            }
            case Claim.InProgress inProgress -> {
                return new ManualPaymentResult.Busy(retryAfter(inProgress.lockedUntil()));
            }
            case Claim.Replay replay -> {
                return replayed(replay.response());
            }
            case Claim.Acquired acquired -> {
                if (acquired.takenOver()) {
                    log.info("Tiếp quản khóa idempotency hết lease: {}", key);
                }
            }
        }
        try {
            return process(command, key);
        } catch (RuntimeException e) {
            releaseQuietly(key);
            throw e;
        }
    }

    private ManualPaymentResult process(CreateManualPaymentCommand command, IdempotencyKey key) {
        // Bước 1: request này đã tạo payment ở lần trước (pod chết / lỗi sau TX1) → không trừ lần nữa
        Optional<Payment> earlier =
                readTx.execute(s -> payments.findByIdempotencyKey(command.paymentIdempotencyKey()));
        if (earlier != null && earlier.isPresent()) {
            return completeWith(key, earlier.get());
        }

        // Bước 2: chọn nguồn dữ liệu kỳ phí
        Optional<Payment> latest =
                readTx.execute(s -> payments.findLatestByPremiumScheduleId(command.premiumScheduleId()));
        Optional<ManualPaymentResult> rejected = checkCollectable(command, key, latest);
        if (rejected.isPresent()) {
            return rejected.get();
        }
        Payment source = latest.orElseThrow();

        try {
            return locks.callWithLock(
                    ExecuteAutoDebitService.lockKey(source.policyId()),
                    ExecuteAutoDebitService.LOCK_WAIT,
                    () -> collect(command, key, source));
        } catch (LockNotAcquiredException e) {
            // Hợp đồng đang có lệnh tiền khác: chưa làm gì, nhả khóa để client gửi lại đúng khóa này
            releaseQuietly(key);
            return new ManualPaymentResult.Busy(ExecuteAutoDebitService.LOCK_WAIT);
        }
    }

    /** Q1 (mặc định "không"), ADR-0013: chỉ thu lại kỳ mà lần thu gần nhất đã FAILED, đúng số tiền của kỳ. */
    private Optional<ManualPaymentResult> checkCollectable(
            CreateManualPaymentCommand command, IdempotencyKey key, Optional<Payment> latest) {
        if (latest == null || latest.isEmpty()) {
            return Optional.of(reject(key, Rejection.INSTALLMENT_NOT_COLLECTABLE,
                    "Kỳ phí chưa từng được thu tự động; API chỉ thu lại kỳ đã thu thất bại"));
        }
        Payment last = latest.get();
        if (last.status() == PaymentStatus.SUCCEEDED) {
            return Optional.of(reject(key, Rejection.INSTALLMENT_ALREADY_PAID, "Kỳ phí đã được thu thành công"));
        }
        if (last.status() != PaymentStatus.FAILED) {
            return Optional.of(reject(key, Rejection.PAYMENT_IN_PROGRESS,
                    "Kỳ phí đang có lần thu chưa kết thúc (" + last.status() + ")"));
        }
        if (!last.amount().equals(command.amount())) {
            return Optional.of(reject(key, Rejection.AMOUNT_MISMATCH,
                    "Số tiền phải đúng bằng phí của kỳ: " + last.amount()));
        }
        return Optional.empty();
    }

    /** Bước 3-5, chạy khi đang giữ lock hợp đồng. */
    private ManualPaymentResult collect(CreateManualPaymentCommand command, IdempotencyKey key, Payment source) {
        Payment processing;
        try {
            processing = tx.execute(s -> {
                Instant now = clock.instant();
                Payment pending = Payment.initiate(
                        ids.newId(), source.charge(), PaymentChannel.MANUAL_API, command.paymentIdempotencyKey(), now);
                Payment saved = payments.insert(pending);
                return payments.update(saved.markProcessing(now), PaymentStatus.PENDING);
            });
        } catch (ActivePaymentAlreadyExistsException e) {
            return activePaymentAppeared(command, key);
        }

        BankDebitOutcome outcome = bankStep.callBank(processing);

        Payment completed = tx.execute(s -> {
            Payment saved = bankStep.complete(processing, outcome);
            PaymentView view = PaymentView.of(saved);
            idempotency.complete(key, StoredResponse.of(view, responseStatus(view)), clock.instant());
            return saved;
        });
        log.info("Thu phí qua API xong: paymentId={}, status={}, scheduleId={}",
                completed.id(), completed.status(), completed.premiumScheduleId());
        return new ManualPaymentResult.Completed(PaymentView.of(completed), false);
    }

    /**
     * Giữa bước 2 và TX1 đã có payment còn hiệu lực cho kỳ (auto-debit vừa bắt đầu, hoặc request khác cùng khóa
     * tiếp quản sau khi hết lease). Partial unique index đã chặn; đọc lại để trả đúng kết quả.
     */
    private ManualPaymentResult activePaymentAppeared(CreateManualPaymentCommand command, IdempotencyKey key) {
        Optional<Payment> active =
                readTx.execute(s -> payments.findActiveByPremiumScheduleId(command.premiumScheduleId()));
        if (active == null || active.isEmpty()) {
            // Payment kia vừa FAILED giữa hai câu lệnh: coi như lỗi tạm thời, client gửi lại sẽ được xử lý
            releaseQuietly(key);
            return new ManualPaymentResult.Busy(Duration.ofSeconds(1));
        }
        Payment other = active.get();
        if (other.idempotencyKey().equals(command.paymentIdempotencyKey())) {
            return completeWith(key, other);
        }
        return other.status() == PaymentStatus.SUCCEEDED
                ? reject(key, Rejection.INSTALLMENT_ALREADY_PAID, "Kỳ phí đã được thu thành công")
                : reject(key, Rejection.PAYMENT_IN_PROGRESS,
                        "Kỳ phí đang có lần thu chưa kết thúc (" + other.status() + ")");
    }

    private ManualPaymentResult completeWith(IdempotencyKey key, Payment payment) {
        PaymentView view = PaymentView.of(payment);
        tx.execute(s -> idempotency.complete(key, StoredResponse.of(view, responseStatus(view)), clock.instant()));
        return new ManualPaymentResult.Completed(view, true);
    }

    private ManualPaymentResult reject(IdempotencyKey key, Rejection rejection, String detail) {
        tx.execute(s -> idempotency.complete(key, StoredResponse.of(rejection, detail), clock.instant()));
        return new ManualPaymentResult.Rejected(rejection, detail, false);
    }

    private static ManualPaymentResult replayed(StoredResponse stored) {
        return stored.payment() != null
                ? new ManualPaymentResult.Completed(stored.payment(), true)
                : new ManualPaymentResult.Rejected(stored.rejection(), stored.detail(), true);
    }

    private static int responseStatus(PaymentView view) {
        return new ManualPaymentResult.Completed(view, false).responseStatus();
    }

    private Duration retryAfter(Instant lockedUntil) {
        Duration left = Duration.between(clock.instant(), lockedUntil);
        return left.compareTo(Duration.ofSeconds(1)) < 0 ? Duration.ofSeconds(1) : left;
    }

    private void releaseQuietly(IdempotencyKey key) {
        try {
            tx.execute(s -> {
                idempotency.release(key);
                return null;
            });
        } catch (RuntimeException e) {
            // Không nhả được thì khóa tự hết lease sau 30 s; không che lỗi gốc
            log.warn("Không nhả được khóa idempotency {}: {}", key, e.toString());
        }
    }
}
