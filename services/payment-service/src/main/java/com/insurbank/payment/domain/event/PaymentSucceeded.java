package com.insurbank.payment.domain.event;

import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.PaymentChannel;
import java.time.Instant;
import java.util.UUID;

/** Ngân hàng xác nhận trừ tiền thành công. Khớp {@code contracts/events/PaymentSucceeded.avsc}. */
public record PaymentSucceeded(
        UUID eventId,
        Instant occurredAt,
        UUID paymentId,
        InstallmentCharge charge,
        PaymentChannel channel,
        String bankReference,
        Instant completedAt)
        implements PaymentEvent {

    @Override
    public UUID policyId() {
        return charge.policyId();
    }

    @Override
    public String eventType() {
        return "PaymentSucceeded";
    }
}
