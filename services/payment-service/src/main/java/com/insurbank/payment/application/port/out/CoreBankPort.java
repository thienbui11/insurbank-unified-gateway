package com.insurbank.payment.application.port.out;

import com.insurbank.payment.domain.model.Money;
import java.util.Objects;
import java.util.UUID;

/**
 * Lệnh trích nợ sang core banking.
 *
 * <p>Hợp đồng với adapter:
 *
 * <ul>
 *   <li>Ngân hàng idempotent theo {@code externalRef} (= {@code payment.id}): gửi lại cùng ref không trừ hai lần.
 *   <li>Chỉ trả {@link BankDebitOutcome.Approved} / {@link BankDebitOutcome.Declined} khi ngân hàng trả lời chắc
 *       chắn. Timeout, lỗi mạng, phản hồi không đọc được → {@link BankDebitOutcome.Unknown} hoặc ném exception;
 *       use case coi cả hai là "không biết" và KHÔNG retry.
 *   <li>Không được gọi trong transaction DB của Payment Service (ADR-0007).
 * </ul>
 */
public interface CoreBankPort {

    BankDebitOutcome debit(DebitInstruction instruction);

    record DebitInstruction(UUID externalRef, String accountRef, Money amount) {

        public DebitInstruction {
            Objects.requireNonNull(externalRef, "externalRef");
            Objects.requireNonNull(accountRef, "accountRef");
            Objects.requireNonNull(amount, "amount");
        }

        @Override
        public String toString() {
            return "DebitInstruction[externalRef=" + externalRef + ", amount=" + amount + "]";
        }
    }

    sealed interface BankDebitOutcome {

        /** Ngân hàng đã trừ tiền. */
        record Approved(String bankReference) implements BankDebitOutcome {}

        /**
         * Ngân hàng từ chối, chắc chắn chưa trừ tiền.
         *
         * @param retryable thu lại sau có thể thành công không (hết tiền: có; tài khoản đóng: không)
         */
        record Declined(String code, String message, boolean retryable) implements BankDebitOutcome {}

        /** Không biết đã trừ hay chưa. */
        record Unknown(String reason) implements BankDebitOutcome {}
    }
}
