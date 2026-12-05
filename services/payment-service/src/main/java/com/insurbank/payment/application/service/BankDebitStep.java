package com.insurbank.payment.application.service;

import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankDebitOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.DebitInstruction;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Bước 2-3 của ADR-0007, dùng chung cho mọi kênh thu (auto-debit, MANUAL_API): gọi ngân hàng một lần và chốt kết quả.
 * Đặt một chỗ để luồng chạm tới tiền chỉ được viết (và review) một lần.
 */
final class BankDebitStep {

    private static final Logger log = LoggerFactory.getLogger(BankDebitStep.class);

    private final PaymentPersistencePort payments;
    private final OutboxPort outbox;
    private final CoreBankPort coreBank;
    private final IdGenerator ids;
    private final Clock clock;

    BankDebitStep(
            PaymentPersistencePort payments, OutboxPort outbox, CoreBankPort coreBank, IdGenerator ids, Clock clock) {
        this.payments = payments;
        this.outbox = outbox;
        this.coreBank = coreBank;
        this.ids = ids;
        this.clock = clock;
    }

    /**
     * Gọi ngân hàng đúng một lần, NGOÀI transaction, {@code external_ref = payment.id}. Mọi lỗi đều thành
     * {@link BankDebitOutcome.Unknown}: không biết tiền đã bị trừ hay chưa thì tuyệt đối không retry.
     */
    BankDebitOutcome callBank(Payment processing) {
        DebitInstruction instruction = new DebitInstruction(
                processing.id(),
                processing.debitAccountRef(),
                processing.amount(),
                processing.debitInstructionExpiresAt());
        try {
            BankDebitOutcome outcome = coreBank.debit(instruction);
            return outcome != null ? outcome : new BankDebitOutcome.Unknown("Ngân hàng không trả kết quả");
        } catch (RuntimeException e) {
            log.warn("Gọi ngân hàng lỗi, đánh dấu UNKNOWN: paymentId={}, error={}", processing.id(), e.toString());
            return new BankDebitOutcome.Unknown(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /**
     * Chốt kết quả + ghi outbox. Phải chạy TRONG transaction TX2 của caller, để caller ghi thêm (VD idempotency
     * {@code COMPLETED}) vào cùng commit.
     */
    Payment complete(Payment processing, BankDebitOutcome outcome) {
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
                    // Không phát sự kiện: Policy giữ kỳ phí ở COLLECTING cho tới khi đối soát xong (ADR-0012)
                    payments.update(processing.markUnknown(unknown.reason(), now), PaymentStatus.PROCESSING);
        };
    }
}
