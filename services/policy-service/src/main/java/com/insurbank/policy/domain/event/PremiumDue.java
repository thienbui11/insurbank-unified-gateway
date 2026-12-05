package com.insurbank.policy.domain.event;

import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PremiumSchedule;
import com.insurbank.policy.domain.model.ScheduleStatus;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * Một kỳ phí vừa chuyển sang {@code COLLECTING}: yêu cầu Payment thu tiền (hợp đồng {@code PremiumDue.avsc}).
 *
 * <p>{@code eventId} = {@code outbox_event.id}; Payment dùng nó làm khóa inbox. {@code collectAttempt} cho Payment
 * ghép khóa idempotency {@code autodebit:{premiumScheduleId}:{collectAttempt}}.
 */
public record PremiumDue(
        UUID eventId,
        Instant occurredAt,
        UUID policyId,
        String policyNumber,
        UUID premiumScheduleId,
        int installmentNo,
        LocalDate dueDate,
        Money amount,
        String customerRef,
        String debitAccountRef,
        int collectAttempt) {

    public static final String EVENT_TYPE = "PremiumDue";

    public PremiumDue {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(policyNumber, "policyNumber");
        Objects.requireNonNull(premiumScheduleId, "premiumScheduleId");
        Objects.requireNonNull(dueDate, "dueDate");
        Objects.requireNonNull(amount, "amount");
        Objects.requireNonNull(customerRef, "customerRef");
        Objects.requireNonNull(debitAccountRef, "debitAccountRef");
        if (collectAttempt < 1) {
            throw new IllegalArgumentException("collectAttempt phải >= 1: " + collectAttempt);
        }
    }

    /** Chỉ phát cho kỳ đang {@code COLLECTING} của một hợp đồng còn thu phí. */
    public static PremiumDue of(UUID eventId, Instant occurredAt, PremiumSchedule collecting, Policy policy) {
        if (collecting.status() != ScheduleStatus.COLLECTING) {
            throw new IllegalArgumentException("Kỳ " + collecting.id() + " chưa COLLECTING: " + collecting.status());
        }
        if (!collecting.policyId().equals(policy.id())) {
            throw new IllegalArgumentException("Kỳ " + collecting.id() + " không thuộc hợp đồng " + policy.id());
        }
        if (!policy.status().collectsPremium()) {
            throw new IllegalArgumentException("Hợp đồng " + policy.id() + " đang " + policy.status() + ", không thu phí");
        }
        return new PremiumDue(
                eventId,
                occurredAt,
                policy.id(),
                policy.policyNumber(),
                collecting.id(),
                collecting.installmentNo(),
                collecting.dueDate(),
                collecting.amount(),
                policy.customerRef(),
                policy.debitAccountRef(),
                collecting.collectAttempts());
    }

    public String eventType() {
        return EVENT_TYPE;
    }
}
