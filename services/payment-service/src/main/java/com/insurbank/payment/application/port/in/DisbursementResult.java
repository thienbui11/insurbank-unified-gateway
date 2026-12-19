package com.insurbank.payment.application.port.in;

import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import java.util.UUID;

/**
 * Kết quả chi bồi thường.
 *
 * @param replayed {@code true} khi lần này không gọi ngân hàng mà trả về lệnh chi đã có của claim
 */
public record DisbursementResult(
        UUID disbursementId, DisbursementStatus status, String bankReference, String failureCode, boolean replayed) {

    public static DisbursementResult processed(Disbursement disbursement) {
        return from(disbursement, false);
    }

    public static DisbursementResult replayed(Disbursement disbursement) {
        return from(disbursement, true);
    }

    private static DisbursementResult from(Disbursement d, boolean replayed) {
        return new DisbursementResult(d.id(), d.status(), d.bankReference(), d.failureCode(), replayed);
    }
}
