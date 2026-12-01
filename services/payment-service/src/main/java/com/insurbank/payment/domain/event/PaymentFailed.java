package com.insurbank.payment.domain.event;

import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.PaymentChannel;
import java.time.Instant;
import java.util.UUID;

/**
 * Ngân hàng từ chối trừ tiền (trạng thái cuối {@code FAILED}). Khớp {@code contracts/events/PaymentFailed.avsc}.
 *
 * <p>{@code retryable} cho Policy biết có nên lên lịch thu lại không (VD hết tiền: có; tài khoản bị khóa: không).
 * Trạng thái {@code UNKNOWN} không phát sự kiện này.
 */
public record PaymentFailed(
        UUID eventId,
        Instant occurredAt,
        UUID paymentId,
        InstallmentCharge charge,
        PaymentChannel channel,
        String failureCode,
        String failureMessage,
        boolean retryable,
        Instant completedAt)
        implements PaymentEvent {

    @Override
    public UUID policyId() {
        return charge.policyId();
    }

    @Override
    public String eventType() {
        return "PaymentFailed";
    }
}
