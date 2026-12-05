package com.insurbank.policy.domain.model;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** Dữ liệu mẫu cho unit test. Giá trị hư cấu. */
public final class PolicyFixtures {

    public static final Instant NOW = Instant.parse("2026-11-15T01:00:00Z"); // 08:00 giờ Việt Nam
    public static final UUID POLICY_ID = UUID.fromString("0193f000-0000-7000-8000-000000000101");
    public static final UUID SCHEDULE_ID = UUID.fromString("0193f000-0000-7000-8000-000000000403");

    private PolicyFixtures() {}

    public static Policy policy(PolicyStatus status) {
        return Policy.restore(POLICY_ID, "SK-2026-000187", "CUS-00187", "ACCTKN-00187-01", status, 30, 3L, NOW);
    }

    public static PremiumSchedule.Builder schedule(ScheduleStatus status) {
        return PremiumSchedule.restore()
                .id(SCHEDULE_ID)
                .policyId(POLICY_ID)
                .installmentNo(9)
                .dueDate(LocalDate.of(2026, 11, 15))
                .amount(Money.of("500000", "VND"))
                .status(status)
                .collectAttempts(0)
                .nextAttemptAt(null)
                .version(1L)
                .updatedAt(NOW.minusSeconds(3600));
    }

    public static PremiumSchedule dueSchedule() {
        return schedule(ScheduleStatus.SCHEDULED).nextAttemptAt(NOW).build();
    }

    public static PremiumSchedule collecting(int attempts) {
        return schedule(ScheduleStatus.COLLECTING).collectAttempts(attempts).build();
    }
}
