package com.insurbank.policy.domain.model;

import static com.insurbank.policy.domain.model.PolicyFixtures.NOW;
import static com.insurbank.policy.domain.model.PolicyFixtures.collecting;
import static com.insurbank.policy.domain.model.PolicyFixtures.dueSchedule;
import static com.insurbank.policy.domain.model.PolicyFixtures.schedule;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.policy.domain.exception.InvalidScheduleTransitionException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class PremiumScheduleTest {

    private static final UUID PAYMENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000999");

    @Nested
    class StartCollection {

        @Test
        @DisplayName("Kỳ đến hạn: COLLECTING, tăng số lần thu, xóa lịch thu lại")
        void shouldStartCollectionOfDueInstallment() {
            PremiumSchedule started = dueSchedule().startCollection(NOW);

            assertThat(started.status()).isEqualTo(ScheduleStatus.COLLECTING);
            assertThat(started.collectAttempts()).isEqualTo(1);
            assertThat(started.nextAttemptAt()).isNull();
            assertThat(started.updatedAt()).isEqualTo(NOW);
            assertThat(started.version()).isEqualTo(1L); // version do adapter tăng khi lưu
        }

        @Test
        void shouldRetryOverdueInstallmentAsNewAttempt() {
            PremiumSchedule overdue = schedule(ScheduleStatus.OVERDUE).collectAttempts(1).nextAttemptAt(NOW).build();

            assertThat(overdue.startCollection(NOW).collectAttempts()).isEqualTo(2);
        }

        @Test
        void shouldRejectInstallmentNotDueYet() {
            PremiumSchedule future = schedule(ScheduleStatus.SCHEDULED).nextAttemptAt(NOW.plusSeconds(1)).build();

            assertThatThrownBy(() -> future.startCollection(NOW)).isInstanceOf(InvalidScheduleTransitionException.class);
        }

        @Test
        void shouldNotAutoCollectOverdueInstallmentWithoutRetrySchedule() {
            PremiumSchedule manualOnly = schedule(ScheduleStatus.OVERDUE).collectAttempts(1).build();

            assertThat(manualOnly.isDue(NOW)).isFalse();
            assertThatThrownBy(() -> manualOnly.startCollection(NOW))
                    .isInstanceOf(InvalidScheduleTransitionException.class);
        }

        @ParameterizedTest
        @EnumSource(value = ScheduleStatus.class, names = {"COLLECTING", "CANCELLED"})
        void shouldRejectInstallmentThatIsNotWaitingForCollection(ScheduleStatus status) {
            PremiumSchedule s = schedule(status).nextAttemptAt(NOW).build();

            assertThatThrownBy(() -> s.startCollection(NOW)).isInstanceOf(InvalidScheduleTransitionException.class);
        }
    }

    @Nested
    class Results {

        @ParameterizedTest
        @EnumSource(value = ScheduleStatus.class, names = {"SCHEDULED", "COLLECTING", "OVERDUE"})
        @DisplayName("Tiền đã trừ thì ghi nhận PAID dù kỳ đang ở trạng thái chờ nào")
        void shouldMarkPaidFromAnyUnpaidState(ScheduleStatus status) {
            Instant paidAt = NOW.minusSeconds(5);
            PremiumSchedule paid = schedule(status).nextAttemptAt(NOW).build().markPaid(PAYMENT_ID, paidAt, NOW);

            assertThat(paid.status()).isEqualTo(ScheduleStatus.PAID);
            assertThat(paid.paidAt()).isEqualTo(paidAt);
            assertThat(paid.nextAttemptAt()).isNull();
            assertThat(paid.isPaidBy(PAYMENT_ID)).isTrue();
        }

        @Test
        void shouldNotMarkPaidTwice() {
            PremiumSchedule paid = collecting(1).markPaid(PAYMENT_ID, NOW, NOW);

            assertThatThrownBy(() -> paid.markPaid(UUID.randomUUID(), NOW, NOW))
                    .isInstanceOf(InvalidScheduleTransitionException.class);
        }

        @Test
        void shouldMarkCollectingInstallmentOverdueWithRetrySchedule() {
            Instant retryAt = NOW.plusSeconds(86_400);
            PremiumSchedule overdue = collecting(1).markOverdue(PAYMENT_ID, retryAt, NOW);

            assertThat(overdue.status()).isEqualTo(ScheduleStatus.OVERDUE);
            assertThat(overdue.nextAttemptAt()).isEqualTo(retryAt);
            assertThat(overdue.lastPaymentId()).isEqualTo(PAYMENT_ID);
            assertThat(overdue.isInArrears()).isTrue();
        }

        @Test
        @DisplayName("Thu tay thất bại cho kỳ OVERDUE không làm dời lịch thu lại tự động")
        void shouldKeepRetryScheduleWhenManualRecollectionFails() {
            Instant retryAt = NOW.plusSeconds(86_400);
            PremiumSchedule overdue = schedule(ScheduleStatus.OVERDUE).collectAttempts(1).nextAttemptAt(retryAt).build();

            PremiumSchedule after = overdue.recordFailedRecollection(PAYMENT_ID, NOW);

            assertThat(after.status()).isEqualTo(ScheduleStatus.OVERDUE);
            assertThat(after.nextAttemptAt()).isEqualTo(retryAt);
            assertThat(after.lastPaymentId()).isEqualTo(PAYMENT_ID);
        }

        @Test
        @DisplayName("Tiền bị trừ cho kỳ đã hủy: giữ CANCELLED, ghi lại payment để hoàn tiền")
        void shouldRecordPaymentOnCancelledInstallmentWithoutMarkingPaid() {
            PremiumSchedule after = schedule(ScheduleStatus.CANCELLED).build()
                    .recordPaymentAfterCancellation(PAYMENT_ID, NOW);

            assertThat(after.status()).isEqualTo(ScheduleStatus.CANCELLED);
            assertThat(after.lastPaymentId()).isEqualTo(PAYMENT_ID);
            assertThat(after.paidAt()).isNull();
        }
    }

    @Test
    @DisplayName("Kỳ nợ = OVERDUE, hoặc đang thu lại từ lần thứ hai")
    void shouldDetectArrears() {
        assertThat(collecting(1).isInArrears()).isFalse();
        assertThat(collecting(2).isInArrears()).isTrue();
        assertThat(schedule(ScheduleStatus.OVERDUE).collectAttempts(1).build().isInArrears()).isTrue();
        assertThat(dueSchedule().isInArrears()).isFalse();
    }

    @Test
    void shouldEnforceSameInvariantAsCheckConstraintOnPaidAt() {
        assertThatThrownBy(() -> schedule(ScheduleStatus.PAID).build()).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> schedule(ScheduleStatus.OVERDUE).paidAt(NOW).build())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
