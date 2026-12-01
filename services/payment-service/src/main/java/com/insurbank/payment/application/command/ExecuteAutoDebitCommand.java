package com.insurbank.payment.application.command;

import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import java.util.Objects;
import java.util.UUID;

/**
 * Yêu cầu thu phí tự động cho một kỳ phí, map 1-1 từ sự kiện {@code PremiumDue} (contracts/events).
 *
 * <p>{@code collectAttempt} là lần thu thứ mấy của kỳ này: lần thu lại sau {@code FAILED} có khóa idempotency mới
 * nên được tạo payment mới, còn sự kiện bị giao lặp của cùng một lần thu thì không.
 */
public record ExecuteAutoDebitCommand(InstallmentCharge charge, int collectAttempt) {

    public ExecuteAutoDebitCommand {
        Objects.requireNonNull(charge, "charge");
        if (collectAttempt <= 0) {
            throw new IllegalArgumentException("collectAttempt phải > 0");
        }
    }

    public static ExecuteAutoDebitCommand of(
            UUID policyId,
            UUID premiumScheduleId,
            int installmentNo,
            int collectAttempt,
            String customerRef,
            String debitAccountRef,
            Money amount) {
        return new ExecuteAutoDebitCommand(
                new InstallmentCharge(policyId, premiumScheduleId, installmentNo, customerRef, debitAccountRef, amount),
                collectAttempt);
    }

    /** Khóa idempotency nghiệp vụ của luồng Kafka (ADR-0006): {@code autodebit:{premiumScheduleId}:{collectAttempt}}. */
    public String idempotencyKey() {
        return "autodebit:" + charge.premiumScheduleId() + ":" + collectAttempt;
    }

    public UUID premiumScheduleId() {
        return charge.premiumScheduleId();
    }
}
