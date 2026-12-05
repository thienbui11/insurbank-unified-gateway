package com.insurbank.policy.adapter.out.persistence;

import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PolicyStatus;
import com.insurbank.policy.domain.model.PremiumSchedule;
import com.insurbank.policy.domain.model.ScheduleStatus;

/** Chuyển đổi domain ↔ entity, viết tay: ít field, dễ đọc khi review. */
final class PolicyPersistenceMapper {

    private PolicyPersistenceMapper() {}

    static Policy toDomain(PolicyJpaEntity e) {
        return Policy.restore(
                e.getId(),
                e.getPolicyNumber(),
                e.getCustomerRef(),
                e.getDebitAccountRef(),
                PolicyStatus.valueOf(e.getStatus()),
                e.getGracePeriodDays(),
                e.getVersion(),
                e.getUpdatedAt());
    }

    static PremiumSchedule toDomain(PremiumScheduleJpaEntity e) {
        return PremiumSchedule.restore()
                .id(e.getId())
                .policyId(e.getPolicyId())
                .installmentNo(e.getInstallmentNo())
                .dueDate(e.getDueDate())
                .amount(Money.of(e.getAmount(), e.getCurrency().trim()))
                .status(ScheduleStatus.valueOf(e.getStatus()))
                .collectAttempts(e.getCollectAttempts())
                .nextAttemptAt(e.getNextAttemptAt())
                .lastPaymentId(e.getLastPaymentId())
                .paidAt(e.getPaidAt())
                .version(e.getVersion())
                .updatedAt(e.getUpdatedAt())
                .build();
    }

    /** Chỉ các cột được phép đổi; hợp đồng, số kỳ, ngày đến hạn, số tiền là bất biến. */
    static void copyMutableState(PremiumSchedule s, PremiumScheduleJpaEntity e) {
        e.setStatus(s.status().name());
        e.setCollectAttempts(toShort(s.collectAttempts()));
        e.setNextAttemptAt(s.nextAttemptAt());
        e.setLastPaymentId(s.lastPaymentId());
        e.setPaidAt(s.paidAt());
        e.setUpdatedAt(s.updatedAt());
    }

    private static Short toShort(int value) {
        if (value > Short.MAX_VALUE) {
            throw new IllegalArgumentException("collect_attempts vượt SMALLINT: " + value);
        }
        return (short) value;
    }
}
