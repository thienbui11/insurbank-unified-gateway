package com.insurbank.payment.application.service;

import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.in.AutoDebitResult;
import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankDebitOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.DebitInstruction;
import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.InboxPort;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.domain.exception.ActivePaymentAlreadyExistsException;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Thu phí tự động bằng <b>hai transaction ngắn kẹp lời gọi ngân hàng</b> (ADR-0007), trong Redis lock theo hợp
 * đồng (ADR-0006).
 *
 * <pre>
 * 0. (đọc)  Đã có payment cho khóa autodebit:{scheduleId}:{attempt}? → trả lại, không lấy lock, không gọi ngân hàng.
 *    LOCK   lock:policy:{policyId}, chờ tối đa 2 s. Không lấy được → LockNotAcquiredException, chưa làm gì.
 * 1. TX1    Inbox(eventId) + INSERT payment PENDING → PROCESSING trong một commit.
 *           Sự kiện đã nhận / trùng partial unique index → trả payment đang hiệu lực.
 * 2. ---    Gọi ngân hàng NGOÀI transaction, external_ref = payment.id. Không retry.
 * 3. TX2    SUCCEEDED / FAILED + outbox trong một commit; timeout → UNKNOWN, không phát sự kiện.
 *    UNLOCK
 * </pre>
 *
 * <p>Vì sao không dùng một {@code @Transactional} bao hết: khi ngân hàng chậm, mỗi request giữ một connection DB
 * suốt thời gian chờ và pool cạn; rollback cũng không hoàn được tiền đã trừ. Transaction được mở bằng
 * {@link TransactionOperations} (không phải {@code @Transactional} trên method nội bộ) vì gọi method
 * {@code @Transactional} trong cùng class không đi qua proxy nên không có transaction.
 *
 * <p>Vì sao inbox nằm trong TX1 chứ không ở transaction riêng phía trước: nếu commit inbox trước rồi pod chết trước
 * TX1, lần giao lại thấy "đã xử lý" và bỏ qua, kỳ phí không bao giờ được thu. Ghi chung TX1 thì commit là có cả
 * dấu vết sự kiện lẫn ý định trừ tiền; pod chết sau TX1 để lại payment PROCESSING cho job đối soát.
 *
 * <p>Đúng đắn không dựa vào bước 0 hay Redis lock: lock có thể mất (GC pause, Redis failover) và hai luồng có thể
 * cùng vượt qua bước 0; khi đó khóa chính của inbox và partial unique index ở TX1 vẫn chỉ cho một luồng đi tiếp.
 */
public class ExecuteAutoDebitService implements ExecuteAutoDebitUseCase {

    /** ADR-0006: chờ lock tối đa 2 giây; lâu hơn thì trả luồng consumer về cho Kafka thay vì đứng chờ. */
    static final Duration LOCK_WAIT = Duration.ofSeconds(2);

    private static final Logger log = LoggerFactory.getLogger(ExecuteAutoDebitService.class);

    private final PaymentPersistencePort payments;
    private final OutboxPort outbox;
    private final InboxPort inbox;
    private final CoreBankPort coreBank;
    private final DistributedLockPort locks;
    private final IdGenerator ids;
    private final Clock clock;
    private final TransactionOperations tx;
    private final TransactionOperations readTx;

    public ExecuteAutoDebitService(
            PaymentPersistencePort payments,
            OutboxPort outbox,
            InboxPort inbox,
            CoreBankPort coreBank,
            DistributedLockPort locks,
            IdGenerator ids,
            Clock clock,
            TransactionOperations tx,
            TransactionOperations readTx) {
        this.payments = payments;
        this.outbox = outbox;
        this.inbox = inbox;
        this.coreBank = coreBank;
        this.locks = locks;
        this.ids = ids;
        this.clock = clock;
        this.tx = tx;
        this.readTx = readTx;
    }

    /** Khóa Redis theo hợp đồng: mọi lệnh tiền của một hợp đồng xếp hàng, kể cả từ kênh khác sau này (API, claim). */
    static String lockKey(UUID policyId) {
        return "lock:policy:" + policyId;
    }

    @Override
    public AutoDebitResult execute(ExecuteAutoDebitCommand command) {
        // Bước 0: lệnh đã xử lý (kể cả đã FAILED) thì trả lại kết quả cũ, không cần lock, không thu lại
        Optional<Payment> existing = readTx.execute(s -> payments.findByIdempotencyKey(command.idempotencyKey()));
        if (existing != null && existing.isPresent()) {
            log.info("Auto-debit replay theo idempotency key: paymentId={}, status={}",
                    existing.get().id(), existing.get().status());
            return AutoDebitResult.replayed(existing.get());
        }
        return locks.callWithLock(lockKey(command.policyId()), LOCK_WAIT, () -> collect(command));
    }

    /** Bước 1-3, chạy khi đang giữ lock. */
    private AutoDebitResult collect(ExecuteAutoDebitCommand command) {
        // Bước 1 (TX1): ghi nhận sự kiện + ý định trước khi chạm vào tiền
        Started started;
        try {
            started = tx.execute(s -> start(command));
        } catch (ActivePaymentAlreadyExistsException e) {
            return replayActivePayment(command, e);
        }
        if (started.alreadyHandled()) {
            log.info("Sự kiện {} / khóa {} đã được xử lý: paymentId={}, status={}",
                    command.eventId(), command.idempotencyKey(), started.payment().id(), started.payment().status());
            return AutoDebitResult.replayed(started.payment());
        }
        Payment processing = started.payment();

        // Bước 2: gọi ngân hàng, không giữ connection DB
        BankDebitOutcome outcome = callBank(processing);

        // Bước 3 (TX2): chốt kết quả + outbox trong một commit
        Payment completed = tx.execute(s -> complete(processing, outcome));
        log.info("Auto-debit xong: paymentId={}, status={}, scheduleId={}",
                completed.id(), completed.status(), completed.premiumScheduleId());
        return AutoDebitResult.processed(completed);
    }

    private Started start(ExecuteAutoDebitCommand command) {
        boolean firstDelivery = inbox.markProcessed(command.eventId());
        // Kiểm tra lại trong TX1: một luồng khác có thể đã xử lý cùng khóa giữa bước 0 và lúc lấy được lock
        Optional<Payment> earlier = payments.findByIdempotencyKey(command.idempotencyKey());
        if (earlier.isPresent()) {
            return new Started(earlier.get(), true);
        }
        if (!firstDelivery) {
            // Inbox và payment được ghi trong cùng TX1, nên có inbox mà không có payment là dữ liệu hỏng
            throw new IllegalStateException(
                    "Sự kiện " + command.eventId() + " đã có trong inbox nhưng không có payment " + command.idempotencyKey());
        }
        Payment pending = Payment.initiate(
                ids.newId(), command.charge(), PaymentChannel.AUTO_DEBIT, command.idempotencyKey(), clock.instant());
        Payment saved = payments.insert(pending);
        return new Started(payments.update(saved.markProcessing(clock.instant()), PaymentStatus.PENDING), false);
    }

    /**
     * Kỳ phí đã có payment còn hiệu lực (luồng khác vừa tạo, hoặc lần thu trước đang UNKNOWN). Đọc lại trong
     * transaction mới vì transaction vừa lỗi ràng buộc đã bị PostgreSQL hủy (inbox cũng rollback theo).
     */
    private AutoDebitResult replayActivePayment(
            ExecuteAutoDebitCommand command, ActivePaymentAlreadyExistsException conflict) {
        Optional<Payment> active =
                readTx.execute(s -> payments.findActiveByPremiumScheduleId(command.premiumScheduleId()));
        if (active == null || active.isEmpty()) {
            // Payment kia vừa chuyển FAILED giữa hai câu lệnh: để caller (Kafka) giao lại, lần sau sẽ tạo mới được
            throw conflict;
        }
        log.info("Kỳ phí {} đã có payment hiệu lực {} ({}), không trừ tiền lần nữa",
                command.premiumScheduleId(), active.get().id(), active.get().status());
        return AutoDebitResult.replayed(active.get());
    }

    private BankDebitOutcome callBank(Payment payment) {
        DebitInstruction instruction = new DebitInstruction(
                payment.id(), payment.debitAccountRef(), payment.amount(), payment.debitInstructionExpiresAt());
        try {
            BankDebitOutcome outcome = coreBank.debit(instruction);
            return outcome != null ? outcome : new BankDebitOutcome.Unknown("Ngân hàng không trả kết quả");
        } catch (RuntimeException e) {
            // Không biết tiền đã bị trừ hay chưa: tuyệt đối không retry ở đây
            log.warn("Gọi ngân hàng lỗi, đánh dấu UNKNOWN: paymentId={}, error={}", payment.id(), e.toString());
            return new BankDebitOutcome.Unknown(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    private Payment complete(Payment processing, BankDebitOutcome outcome) {
        var now = clock.instant();
        return switch (outcome) {
            case BankDebitOutcome.Approved approved -> {
                Payment saved = payments.update(
                        processing.markSucceeded(approved.bankReference(), now), PaymentStatus.PROCESSING);
                outbox.append(saved.succeededEvent(ids.newId(), now));
                yield saved;
            }
            case BankDebitOutcome.Declined declined -> {
                Payment saved = payments.update(
                        processing.markFailed(declined.code(), declined.message(), now), PaymentStatus.PROCESSING);
                outbox.append(saved.failedEvent(ids.newId(), now, declined.retryable()));
                yield saved;
            }
            case BankDebitOutcome.Unknown unknown ->
                    // Không phát sự kiện: Policy giữ kỳ phí ở COLLECTING cho tới khi đối soát xong
                    payments.update(processing.markUnknown(unknown.reason(), now), PaymentStatus.PROCESSING);
        };
    }

    /**
     * Kết quả TX1.
     *
     * @param alreadyHandled {@code true}: sự kiện/khóa đã được xử lý trước đó, {@code payment} là payment cũ và
     *     KHÔNG được gọi ngân hàng
     */
    private record Started(Payment payment, boolean alreadyHandled) {}
}
