package com.insurbank.payment.domain.exception;

import com.insurbank.payment.domain.model.PaymentStatus;
import java.util.UUID;

/** Chuyển trạng thái không hợp lệ, VD {@code SUCCEEDED → FAILED}. Luôn là lỗi lập trình hoặc dữ liệu bị sửa tay. */
public class InvalidPaymentTransitionException extends RuntimeException {

    private final UUID paymentId;
    private final PaymentStatus from;
    private final PaymentStatus to;

    public InvalidPaymentTransitionException(UUID paymentId, PaymentStatus from, PaymentStatus to) {
        super("Payment " + paymentId + " không thể chuyển từ " + from + " sang " + to);
        this.paymentId = paymentId;
        this.from = from;
        this.to = to;
    }

    public UUID paymentId() {
        return paymentId;
    }

    public PaymentStatus from() {
        return from;
    }

    public PaymentStatus to() {
        return to;
    }
}
