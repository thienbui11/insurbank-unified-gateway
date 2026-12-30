package com.insurbank.payment.application.service;

import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankCreditOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.CreditInstruction;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Gọi ngân hàng ghi có một lần và chốt kết quả, dùng chung cho lần chi đầu và chi lại (ADR-0007, ADR-0023). Đặt một chỗ
 * để luồng chạm tới tiền chỉ được viết (và review) một lần, như {@link BankDebitStep} của thu phí.
 */
final class BankCreditStep {

    private static final Logger log = LoggerFactory.getLogger(BankCreditStep.class);

    private final DisbursementPersistencePort disbursements;
    private final CoreBankPort coreBank;
    private final Clock clock;

    BankCreditStep(DisbursementPersistencePort disbursements, CoreBankPort coreBank, Clock clock) {
        this.disbursements = disbursements;
        this.coreBank = coreBank;
        this.clock = clock;
    }

    /**
     * Gọi ngân hàng đúng một lần, NGOÀI transaction, {@code external_ref = disbursement.id}. Mọi lỗi đều thành
     * {@link BankCreditOutcome.Unknown}: không biết tiền đã vào tài khoản khách hay chưa thì tuyệt đối không gửi lại.
     */
    BankCreditOutcome callBank(Disbursement processing) {
        CreditInstruction instruction = new CreditInstruction(
                processing.id(),
                processing.payoutAccountRef(),
                processing.amount(),
                processing.creditInstructionExpiresAt());
        try {
            BankCreditOutcome outcome = coreBank.credit(instruction);
            return outcome != null ? outcome : new BankCreditOutcome.Unknown("Ngân hàng không trả kết quả");
        } catch (RuntimeException e) {
            log.warn("Gọi ngân hàng ghi có lỗi, đánh dấu UNKNOWN: disbursementId={}, error={}",
                    processing.id(), e.toString());
            return new BankCreditOutcome.Unknown(e.getClass().getSimpleName() + ": " + e.getMessage());
        }
    }

    /** Chốt kết quả. Phải chạy TRONG transaction TX2 của caller. */
    Disbursement complete(Disbursement processing, BankCreditOutcome outcome) {
        Instant now = now();
        Disbursement next = switch (outcome) {
            case BankCreditOutcome.Credited credited -> processing.markSucceeded(credited.bankReference(), now);
            case BankCreditOutcome.Declined declined -> processing.markFailed(declined.code(), declined.message(), now);
            case BankCreditOutcome.Unknown unknown -> processing.markUnknown(unknown.reason(), now);
        };
        return disbursements.update(next, DisbursementStatus.PROCESSING);
    }

    /**
     * Thời điểm cắt về micro giây (độ chính xác của {@code TIMESTAMPTZ}), để hạn lệnh gửi ngân hàng trùng khớp với giá trị
     * đối soát tính lại từ DB. Mọi thời điểm ghi vào lệnh chi phải lấy từ đây.
     */
    Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}
