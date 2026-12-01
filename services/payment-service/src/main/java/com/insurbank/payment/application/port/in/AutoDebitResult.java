package com.insurbank.payment.application.port.in;

import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.util.UUID;

/**
 * Kết quả thu phí.
 *
 * @param replayed {@code true} khi lệnh này không gọi ngân hàng mà trả về payment đã có (trùng khóa idempotency
 *     hoặc kỳ phí đã có payment còn hiệu lực). Trạng thái lúc đó có thể vẫn là {@code PROCESSING} nếu lần xử lý
 *     đầu tiên chưa xong.
 */
public record AutoDebitResult(
        UUID paymentId, PaymentStatus status, String bankReference, String failureCode, boolean replayed) {

    public static AutoDebitResult processed(Payment payment) {
        return from(payment, false);
    }

    public static AutoDebitResult replayed(Payment payment) {
        return from(payment, true);
    }

    private static AutoDebitResult from(Payment payment, boolean replayed) {
        return new AutoDebitResult(
                payment.id(), payment.status(), payment.bankReference(), payment.failureCode(), replayed);
    }
}
