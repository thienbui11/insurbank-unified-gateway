package com.insurbank.payment.domain.exception;

import com.insurbank.payment.domain.model.DisbursementStatus;
import java.util.UUID;

/** Chuyển trạng thái lệnh chi không hợp lệ, VD {@code SUCCEEDED → FAILED}. Luôn là lỗi lập trình hoặc dữ liệu hỏng. */
public class InvalidDisbursementTransitionException extends RuntimeException {

    public InvalidDisbursementTransitionException(UUID disbursementId, DisbursementStatus from, DisbursementStatus to) {
        super("Lệnh chi " + disbursementId + " không thể chuyển từ " + from + " sang " + to);
    }
}
