package com.insurbank.policy.application.command;

import com.insurbank.policy.domain.model.Money;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Dữ liệu cần từ {@code PaymentFailed}.
 *
 * @param retryable ngân hàng báo có thể thử lại (VD không đủ số dư) hay không (VD tài khoản đóng)
 */
public record RecordPaymentFailedCommand(
        UUID eventId,
        UUID paymentId,
        UUID policyId,
        UUID premiumScheduleId,
        int installmentNo,
        Money amount,
        String channel,
        String failureCode,
        boolean retryable,
        Instant completedAt) {

    public RecordPaymentFailedCommand {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(premiumScheduleId, "premiumScheduleId");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(failureCode, "failureCode");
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
