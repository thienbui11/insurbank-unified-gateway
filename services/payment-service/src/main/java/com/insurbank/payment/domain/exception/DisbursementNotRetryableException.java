package com.insurbank.payment.domain.exception;

import com.insurbank.payment.domain.model.DisbursementStatus;
import java.util.UUID;

/**
 * Chi lại một lệnh chưa {@code FAILED}: tiền đã đi, hoặc có thể đã đi (ADR-0023). Use case từ chối trước bằng mã lỗi rõ
 * ràng; lỗi này là chốt ở domain cho code gọi sai.
 */
public class DisbursementNotRetryableException extends RuntimeException {

    public DisbursementNotRetryableException(UUID disbursementId, DisbursementStatus status) {
        super("Lệnh chi " + disbursementId + " đang " + status + ", chỉ chi lại được lệnh FAILED");
    }
}
