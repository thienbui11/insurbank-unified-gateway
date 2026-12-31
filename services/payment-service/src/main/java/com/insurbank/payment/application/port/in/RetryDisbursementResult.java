package com.insurbank.payment.application.port.in;

import java.util.Objects;

/** Kết quả {@link RetryDisbursementUseCase}. Adapter web map 1-1 sang HTTP. */
public sealed interface RetryDisbursementResult {

    /**
     * Có lệnh chi lại cho lệnh thất bại này.
     *
     * @param replayed {@code true}: lệnh đã có từ lần bấm trước (hoặc người khác vừa bấm), không gọi ngân hàng lần nữa
     */
    record Processed(DisbursementView disbursement, boolean replayed) implements RetryDisbursementResult {

        public Processed {
            Objects.requireNonNull(disbursement, "disbursement");
        }

        /** 201 khi đã có kết quả cuối; 202 khi chưa chắc (UNKNOWN/PROCESSING), client tra lại bằng GET. */
        public int responseStatus() {
            return disbursement.status().isTerminal() ? 201 : 202;
        }
    }

    /** Không có lệnh chi nào mang id này. */
    record NotFound() implements RetryDisbursementResult {}

    /** Lệnh chưa thất bại nên không chi lại: tiền đã đi, hoặc có thể đã đi. */
    record Rejected(Reason reason) implements RetryDisbursementResult {

        public Rejected {
            Objects.requireNonNull(reason, "reason");
        }
    }

    enum Reason {
        CLAIM_ALREADY_PAID,
        PAYOUT_IN_PROGRESS
    }
}
