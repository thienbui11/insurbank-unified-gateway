package com.insurbank.payment.domain.exception;

import java.util.UUID;

/**
 * Kỳ phí đã có một payment còn hiệu lực (PENDING, PROCESSING, SUCCEEDED, UNKNOWN).
 *
 * <p>Adapter persistence ném lỗi này khi INSERT vi phạm partial unique index
 * {@code uq_payment_active_per_installment}: đây là chốt chặn cuối chống trừ tiền hai lần (ADR-0006). Use case
 * chuyển nó thành kết quả idempotent (trả payment đang hiệu lực), không phải lỗi 500.
 */
public class ActivePaymentAlreadyExistsException extends RuntimeException {

    private final UUID premiumScheduleId;

    public ActivePaymentAlreadyExistsException(UUID premiumScheduleId, Throwable cause) {
        super("Kỳ phí " + premiumScheduleId + " đã có payment còn hiệu lực", cause);
        this.premiumScheduleId = premiumScheduleId;
    }

    public UUID premiumScheduleId() {
        return premiumScheduleId;
    }
}
