package com.insurbank.policy.application.command;

import com.insurbank.policy.domain.model.Money;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Dữ liệu cần từ {@code PaymentSucceeded}. Không mang {@code customerRef}: Policy đã có, không cần lặp lại. */
public record RecordPaymentSucceededCommand(
        UUID eventId,
        UUID paymentId,
        UUID policyId,
        UUID premiumScheduleId,
        int installmentNo,
        Money amount,
        String channel,
        Instant completedAt) {

    public RecordPaymentSucceededCommand {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(premiumScheduleId, "premiumScheduleId");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(completedAt, "completedAt");
        if (installmentNo <= 0) {
            throw new IllegalArgumentException("installmentNo phải > 0: " + installmentNo);
        }
        if (!amount.isPositive()) {
            throw new IllegalArgumentException("amount phải dương: " + amount);
        }
    }

    public PaymentRef ref() {
        return new PaymentRef(eventId, paymentId, policyId, premiumScheduleId, installmentNo, amount);
    }
}
