package com.insurbank.payment.application.service;

import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.in.AutoDebitResult;
import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankDebitOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.DebitInstruction;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.domain.exception.ActivePaymentAlreadyExistsException;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.time.Clock;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Thu phí tự động bằng <b>hai transaction ngắn kẹp lời gọi ngân hàng</b> (ADR-0007).
 *
 * <pre>
 * 0. (đọc)  Đã có payment cho khóa autodebit:{scheduleId}:{attempt}? → trả lại, không gọi ngân hàng.
 * 1. TX1    INSERT payment PENDING → PROCESSING. Trùng partial unique index → trả payment đang hiệu lực.
 * 2. ---    Gọi ngân hàng NGOÀI transaction, external_ref = payment.id. Không retry.
 * 3. TX2    SUCCEEDED / FAILED + outbox trong một commit; timeout → UNKNOWN, không phát sự kiện.
 * </pre>
 *
 * <p>Vì sao không dùng một {@code @Transactional} bao hết: khi ngân hàng chậm, mỗi request giữ một connection DB
 * suốt thời gian chờ và pool cạn; rollback cũng không hoàn được tiền đã trừ. Transaction được mở bằng
 * {@link TransactionOperations} (không phải {@code @Transactional} trên method nội bộ) vì gọi method
 * {@code @Transactional} trong cùng class không đi qua proxy nên không có transaction.
 *
 * <p>Đúng đắn không dựa vào bước 0 hay Redis lock mà dựa vào ràng buộc DB ở bước 1: hai luồng cùng vượt qua bước 0
 * thì luồng sau vẫn bị partial unique index chặn.
 */
public class ExecuteAutoDebitService implements ExecuteAutoDebitUseCase {

    private static final Logger log = LoggerFactory.getLogger(ExecuteAutoDebitService.class);

    private final PaymentPersistencePort payments;
    private final OutboxPort outbox;
    private final CoreBankPort coreBank;
    private final IdGenerator ids;
    private final Clock clock;
    private final TransactionOperations tx;
    private final TransactionOperations readTx;

    public ExecuteAutoDebitService(
            PaymentPersistencePort payments,
            OutboxPort outbox,
            CoreBankPort coreBank,
            IdGenerator ids,
            Clock clock,
            TransactionOperations tx,
            TransactionOperations readTx) {
        this.payments = payments;
        this.outbox = outbox;
        this.coreBank = coreBank;
        this.ids = ids;
        this.clock = clock;
        this.tx = tx;
        this.readTx = readTx;
    }

    @Override
    public AutoDebitResult execute(ExecuteAutoDebitCommand command) {
        // Bước 0: lệnh đã xử lý (kể cả đã FAILED) thì trả lại kết quả cũ, không thu lại cùng một lần thu
        Optional<Payment> existing = readTx.execute(s -> payments.findByIdempotencyKey(command.idempotencyKey()));
        if (existing != null && existing.isPresent()) {
            log.info("Auto-debit replay theo idempotency key: paymentId={}, status={}",
                    existing.get().id(), existing.get().status());
            return AutoDebitResult.replayed(existing.get());
        }

        // Bước 1 (TX1): ghi ý định trước khi chạm vào tiền
        Payment processing;
        try {
            processing = tx.execute(s -> start(command));
        } catch (ActivePaymentAlreadyExistsException e) {
            return replayActivePayment(command, e);
        }

        // Bước 2: gọi ngân hàng, không giữ connection DB
        BankDebitOutcome outcome = callBank(processing);

        // Bước 3 (TX2): chốt kết quả + outbox trong một commit
        Payment completed = tx.execute(s -> complete(processing, outcome));
        log.info("Auto-debit xong: paymentId={}, status={}, scheduleId={}",
                completed.id(), completed.status(), completed.premiumScheduleId());
        return AutoDebitResult.processed(completed);
    }

    private Payment start(ExecuteAutoDebitCommand command) {
        Payment pending = Payment.initiate(
                ids.newId(), command.charge(), PaymentChannel.AUTO_DEBIT, command.idempotencyKey(), clock.instant());
        Payment saved = payments.insert(pending);
        return payments.update(saved.markProcessing(clock.instant()), PaymentStatus.PENDING);
    }

    /**
     * Kỳ phí đã có payment còn hiệu lực (luồng khác vừa tạo, hoặc lần thu trước đang UNKNOWN). Đọc lại trong
     * transaction mới vì transaction vừa lỗi ràng buộc đã bị PostgreSQL hủy.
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
        DebitInstruction instruction = new DebitInstruction(payment.id(), payment.debitAccountRef(), payment.amount());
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
}
