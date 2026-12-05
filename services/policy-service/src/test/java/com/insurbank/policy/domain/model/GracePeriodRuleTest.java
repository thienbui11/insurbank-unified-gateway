package com.insurbank.policy.domain.model;

import static com.insurbank.policy.domain.model.PolicyFixtures.collecting;
import static com.insurbank.policy.domain.model.PolicyFixtures.schedule;
import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class GracePeriodRuleTest {

    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");
    private final GracePeriodRule rule = new GracePeriodRule(Duration.ofDays(1), 5, VN);

    @Test
    @DisplayName("Lỗi có thể thử lại: thu lại sau retryInterval")
    void shouldScheduleRetryForRetryableFailure() {
        Instant now = Instant.parse("2026-11-15T01:00:00Z");

        assertThat(rule.nextAttemptAfterFailure(collecting(1), true, 30, now)).contains(now.plus(Duration.ofDays(1)));
    }

    @Test
    void shouldNotRetryNonRetryableFailure() {
        assertThat(rule.nextAttemptAfterFailure(collecting(1), false, 30, Instant.parse("2026-11-15T01:00:00Z")))
                .isEmpty();
    }

    @Test
    void shouldStopAfterMaxAttempts() {
        assertThat(rule.nextAttemptAfterFailure(collecting(5), true, 30, Instant.parse("2026-11-15T01:00:00Z")))
                .isEmpty();
    }

    @Test
    @DisplayName("Không lên lịch thu lại vượt quá ngày ân hạn cuối cùng của kỳ")
    void shouldNotScheduleRetryBeyondGracePeriod() {
        // Kỳ đến hạn 15/11, ân hạn 30 ngày → ngày cuối 15/12 (giờ Việt Nam)
        Instant lastDayMorning = Instant.parse("2026-12-14T01:00:00Z"); // 14/12 08:00 VN → thu lại 15/12: còn hạn
        Instant lastDay = Instant.parse("2026-12-15T01:00:00Z"); // 15/12 08:00 VN → thu lại 16/12: quá hạn

        assertThat(rule.nextAttemptAfterFailure(collecting(2), true, 30, lastDayMorning)).isPresent();
        assertThat(rule.nextAttemptAfterFailure(collecting(2), true, 30, lastDay)).isEmpty();
    }

    @Test
    @DisplayName("Ân hạn tính theo ngày giờ Việt Nam, không theo UTC")
    void shouldExpireGraceByBusinessDateInVietnam() {
        LocalDate due = LocalDate.of(2026, 11, 15);
        // 16/12 00:30 giờ Việt Nam = 15/12 17:30 UTC: theo UTC vẫn là 15/12 nhưng ân hạn đã hết
        Instant justAfterMidnightVn = Instant.parse("2026-12-15T17:30:00Z");
        Instant lastGraceEveningVn = Instant.parse("2026-12-15T16:59:59Z"); // 15/12 23:59:59 VN

        assertThat(rule.graceExpired(due, 30, lastGraceEveningVn)).isFalse();
        assertThat(rule.graceExpired(due, 30, justAfterMidnightVn)).isTrue();
    }

    @Test
    void shouldAllowZeroGraceDays() {
        PremiumSchedule s = schedule(ScheduleStatus.COLLECTING).collectAttempts(1).build();

        assertThat(rule.nextAttemptAfterFailure(s, true, 0, Instant.parse("2026-11-15T01:00:00Z"))).isEmpty();
        assertThat(rule.graceExpired(s.dueDate(), 0, Instant.parse("2026-11-15T18:00:00Z"))).isTrue();
    }
}
