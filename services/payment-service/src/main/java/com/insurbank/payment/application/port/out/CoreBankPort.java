package com.insurbank.payment.application.port.out;

import com.insurbank.payment.domain.model.Money;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Lệnh trích nợ và tra cứu lệnh trích nợ ở core banking.
 *
 * <p>Hợp đồng với adapter:
 *
 * <ul>
 *   <li>Ngân hàng idempotent theo {@code externalRef} (= {@code payment.id}): gửi lại cùng ref không trừ hai lần.
 *   <li>Ngân hàng <b>từ chối lệnh đến sau {@code expiresAt}</b> (ADR-0012). Đây là điều kiện để job đối soát được
 *       coi "ngân hàng không có lệnh" là thất bại chắc chắn: sau hạn, lệnh đang trên đường cũng không còn trừ được.
 *   <li>Chỉ trả {@link BankDebitOutcome.Approved} / {@link BankDebitOutcome.Declined} khi ngân hàng trả lời chắc
 *       chắn. Timeout, lỗi mạng, phản hồi không đọc được → {@link BankDebitOutcome.Unknown} hoặc ném exception;
 *       use case coi cả hai là "không biết" và KHÔNG retry.
 *   <li>Không được gọi trong transaction DB của Payment Service (ADR-0007).
 * </ul>
 */
public interface CoreBankPort {

    BankDebitOutcome debit(DebitInstruction instruction);

    /**
     * Hỏi trạng thái lệnh trích nợ theo {@code externalRef}. Chỉ đọc, không bao giờ trừ tiền, nên gọi lại bao nhiêu
     * lần cũng an toàn.
     *
     * @throws RuntimeException không hỏi được (timeout, ngân hàng lỗi): caller coi như chưa biết và hỏi lại sau
     */
    DebitInquiry inquire(UUID externalRef);

    /**
     * @param expiresAt sau thời điểm này ngân hàng phải từ chối lệnh (xem {@code Payment#debitInstructionExpiresAt})
     */
    record DebitInstruction(UUID externalRef, String accountRef, Money amount, Instant expiresAt) {

        public DebitInstruction {
            Objects.requireNonNull(externalRef, "externalRef");
            Objects.requireNonNull(accountRef, "accountRef");
            Objects.requireNonNull(amount, "amount");
            Objects.requireNonNull(expiresAt, "expiresAt");
        }

        @Override
        public String toString() {
            return "DebitInstruction[externalRef=" + externalRef + ", amount=" + amount + ", expiresAt=" + expiresAt
                    + "]";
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

    /** Câu trả lời của ngân hàng khi tra cứu một lệnh trích nợ. */
    sealed interface DebitInquiry {

        /** Lệnh đã thực hiện, tiền đã bị trừ. */
        record Approved(String bankReference) implements DebitInquiry {}

        /** Lệnh đã bị từ chối, chắc chắn chưa trừ tiền. */
        record Declined(String code, String message, boolean retryable) implements DebitInquiry {}

        /** Ngân hàng đã nhận lệnh nhưng chưa có kết quả cuối. */
        record InProgress() implements DebitInquiry {}

        /**
         * Ngân hàng chưa từng nhận lệnh này. CHƯA đủ để kết luận thất bại: lệnh có thể vẫn đang trên đường. Chỉ chắc
         * chắn khi đã quá {@code expiresAt} của lệnh.
         */
        record NotFound() implements DebitInquiry {}
    }
}
