package com.insurbank.payment.application.command;

import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import java.util.Objects;
import java.util.UUID;

/**
 * Yêu cầu thu phí tự động cho một kỳ phí, map 1-1 từ sự kiện {@code PremiumDue} (contracts/events).
 *
 * <p>{@code eventId} là {@code PremiumDue.eventId}, dùng làm khóa inbox: cùng một message bị Kafka giao lặp thì có
 * cùng {@code eventId}. {@code collectAttempt} là lần thu thứ mấy của kỳ này: lần thu lại sau {@code FAILED} là một
 * sự kiện mới, có khóa idempotency mới nên được tạo payment mới.
 */
public record ExecuteAutoDebitCommand(UUID eventId, InstallmentCharge charge, int collectAttempt) {

    public ExecuteAutoDebitCommand {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(charge, "charge");
        if (collectAttempt <= 0) {
            throw new IllegalArgumentException("collectAttempt phải > 0");
        }
    }

    public static ExecuteAutoDebitCommand of(
            UUID eventId,
            UUID policyId,
            UUID premiumScheduleId,
            int installmentNo,
            int collectAttempt,
            String customerRef,
            String debitAccountRef,
            Money amount) {
        return new ExecuteAutoDebitCommand(
                eventId,
                new InstallmentCharge(policyId, premiumScheduleId, installmentNo, customerRef, debitAccountRef, amount),
                collectAttempt);
    }

    /** Khóa idempotency nghiệp vụ của luồng Kafka (ADR-0006): {@code autodebit:{premiumScheduleId}:{collectAttempt}}. */
    public String idempotencyKey() {
        return "autodebit:" + charge.premiumScheduleId() + ":" + collectAttempt;
    }

    public UUID policyId() {
        return charge.policyId();
    }

    public UUID premiumScheduleId() {
        return charge.premiumScheduleId();
    }
}
