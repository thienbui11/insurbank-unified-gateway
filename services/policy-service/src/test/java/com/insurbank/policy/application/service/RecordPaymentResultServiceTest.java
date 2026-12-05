package com.insurbank.policy.application.service;

import static com.insurbank.policy.domain.model.PolicyFixtures.NOW;
import static com.insurbank.policy.domain.model.PolicyFixtures.POLICY_ID;
import static com.insurbank.policy.domain.model.PolicyFixtures.SCHEDULE_ID;
import static com.insurbank.policy.domain.model.PolicyFixtures.collecting;
import static com.insurbank.policy.domain.model.PolicyFixtures.policy;
import static com.insurbank.policy.domain.model.PolicyFixtures.schedule;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.policy.application.command.RecordPaymentFailedCommand;
import com.insurbank.policy.application.command.RecordPaymentSucceededCommand;
import com.insurbank.policy.application.port.in.InconsistentPaymentResultException;
import com.insurbank.policy.application.port.in.PaymentResultOutcome;
import com.insurbank.policy.domain.model.GracePeriodRule;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.PolicyStatus;
import com.insurbank.policy.domain.model.PremiumSchedule;
import com.insurbank.policy.domain.model.ScheduleStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class RecordPaymentResultServiceTest {

    private static final UUID PAYMENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000999");
    private static final GracePeriodRule RULE =
            new GracePeriodRule(Duration.ofDays(1), 5, ZoneId.of("Asia/Ho_Chi_Minh"));

    private final InMemoryPolicyStore store = new InMemoryPolicyStore();

    private RecordPaymentResultService service(Instant now) {
        return new RecordPaymentResultService(store, store, store, RULE, Clock.fixed(now, ZoneOffset.UTC), store);
    }

    private RecordPaymentResultService service() {
        return service(NOW);
    }

    private static RecordPaymentSucceededCommand succeeded(UUID eventId, UUID paymentId) {
        return new RecordPaymentSucceededCommand(eventId, paymentId, POLICY_ID, SCHEDULE_ID, 9,
                Money.of("500000", "VND"), "AUTO_DEBIT", NOW.minusSeconds(2));
    }

    private static RecordPaymentFailedCommand failed(UUID eventId, boolean retryable) {
        return new RecordPaymentFailedCommand(eventId, PAYMENT_ID, POLICY_ID, SCHEDULE_ID, 9,
                Money.of("500000", "VND"), "AUTO_DEBIT", "INSUFFICIENT_FUNDS", retryable, NOW.minusSeconds(2));
    }

    @Nested
    class Succeeded {

        @Test
        @DisplayName("Inbox + kỳ PAID trong cùng một transaction")
        void shouldMarkInstallmentPaidTogetherWithInbox() {
            store.with(policy(PolicyStatus.ACTIVE)).with(collecting(1));
            UUID eventId = UUID.randomUUID();

            PaymentResultOutcome outcome = service().recordSucceeded(succeeded(eventId, PAYMENT_ID));

            assertThat(outcome).isEqualTo(PaymentResultOutcome.APPLIED);
            PremiumSchedule saved = store.schedules.get(SCHEDULE_ID);
            assertThat(saved.status()).isEqualTo(ScheduleStatus.PAID);
            assertThat(saved.paidAt()).isEqualTo(NOW.minusSeconds(2));
            assertThat(saved.lastPaymentId()).isEqualTo(PAYMENT_ID);
            assertThat(store.writes).containsExactly("1:inbox " + eventId, "1:schedule " + SCHEDULE_ID + " PAID");
        }

        @Test
        @DisplayName("Kafka giao lặp cùng eventId: không làm gì lần hai")
        void shouldIgnoreRedeliveredEvent() {
            store.with(policy(PolicyStatus.ACTIVE)).with(collecting(1));
            UUID eventId = UUID.randomUUID();
            service().recordSucceeded(succeeded(eventId, PAYMENT_ID));

            assertThat(service().recordSucceeded(succeeded(eventId, PAYMENT_ID)))
                    .isEqualTo(PaymentResultOutcome.DUPLICATE_EVENT);
            assertThat(store.writes).hasSize(2);
        }

        @Test
        void shouldTreatSamePaymentWithNewEventIdAsAlreadyApplied() {
            store.with(policy(PolicyStatus.ACTIVE)).with(collecting(1));
            service().recordSucceeded(succeeded(UUID.randomUUID(), PAYMENT_ID));

            assertThat(service().recordSucceeded(succeeded(UUID.randomUUID(), PAYMENT_ID)))
                    .isEqualTo(PaymentResultOutcome.ALREADY_APPLIED);
        }

        @Test
        @DisplayName("Kỳ đã được payment khác trả: phát hiện trừ hai lần, không ghi đè")
        void shouldDetectDoublePaymentWithoutOverwriting() {
            store.with(policy(PolicyStatus.ACTIVE)).with(collecting(1));
            service().recordSucceeded(succeeded(UUID.randomUUID(), PAYMENT_ID));
            UUID otherPayment = UUID.randomUUID();

            PaymentResultOutcome outcome = service().recordSucceeded(succeeded(UUID.randomUUID(), otherPayment));

            assertThat(outcome).isEqualTo(PaymentResultOutcome.DOUBLE_PAYMENT_DETECTED);
            assertThat(outcome.needsAttention()).isTrue();
            assertThat(store.schedules.get(SCHEDULE_ID).lastPaymentId()).isEqualTo(PAYMENT_ID);
        }

        @Test
        @DisplayName("Trả kỳ nợ cuối cùng: hợp đồng GRACE → ACTIVE, có lịch sử")
        void shouldReactivatePolicyWhenLastArrearIsPaid() {
            store.with(policy(PolicyStatus.GRACE)).with(collecting(2));

            assertThat(service().recordSucceeded(succeeded(UUID.randomUUID(), PAYMENT_ID)))
                    .isEqualTo(PaymentResultOutcome.POLICY_REACTIVATED);
            assertThat(store.policies.get(POLICY_ID).status()).isEqualTo(PolicyStatus.ACTIVE);
            assertThat(store.history).singleElement().satisfies(h -> {
                assertThat(h.from()).isEqualTo(PolicyStatus.GRACE);
                assertThat(h.to()).isEqualTo(PolicyStatus.ACTIVE);
                assertThat(h.changedBy()).isEqualTo("system:payment-result");
            });
        }

        @Test
        void shouldStayInGraceWhileOtherArrearsRemain() {
            PremiumSchedule olderArrear = schedule(ScheduleStatus.OVERDUE).id(UUID.randomUUID()).installmentNo(8)
                    .dueDate(LocalDate.of(2026, 10, 15)).collectAttempts(3).build();
            store.with(policy(PolicyStatus.GRACE)).with(collecting(2)).with(olderArrear);

            assertThat(service().recordSucceeded(succeeded(UUID.randomUUID(), PAYMENT_ID)))
                    .isEqualTo(PaymentResultOutcome.APPLIED);
            assertThat(store.policies.get(POLICY_ID).status()).isEqualTo(PolicyStatus.GRACE);
        }

        @Test
        @DisplayName("Thu được tiền khi hợp đồng đã LAPSED: ghi PAID, không tự khôi phục, cần xem xét")
        void shouldRecordPaymentOnLapsedPolicyWithoutReinstating() {
            store.with(policy(PolicyStatus.LAPSED)).with(schedule(ScheduleStatus.OVERDUE).collectAttempts(2).build());

            PaymentResultOutcome outcome = service().recordSucceeded(succeeded(UUID.randomUUID(), PAYMENT_ID));

            assertThat(outcome).isEqualTo(PaymentResultOutcome.PAID_ON_INACTIVE_POLICY);
            assertThat(store.schedules.get(SCHEDULE_ID).status()).isEqualTo(ScheduleStatus.PAID);
            assertThat(store.policies.get(POLICY_ID).status()).isEqualTo(PolicyStatus.LAPSED);
        }

        @Test
        void shouldKeepCancelledInstallmentAndFlagRefund() {
            store.with(policy(PolicyStatus.CANCELLED)).with(schedule(ScheduleStatus.CANCELLED).build());

            assertThat(service().recordSucceeded(succeeded(UUID.randomUUID(), PAYMENT_ID)))
                    .isEqualTo(PaymentResultOutcome.PAID_ON_CANCELLED_INSTALLMENT);
            assertThat(store.schedules.get(SCHEDULE_ID).status()).isEqualTo(ScheduleStatus.CANCELLED);
            assertThat(store.schedules.get(SCHEDULE_ID).lastPaymentId()).isEqualTo(PAYMENT_ID);
        }
    }

    @Nested
    class Failed {

        @Test
        @DisplayName("Thu thất bại lần đầu: kỳ OVERDUE + lịch thu lại, hợp đồng ACTIVE → GRACE, một transaction")
        void shouldMarkOverdueAndEnterGrace() {
            store.with(policy(PolicyStatus.ACTIVE)).with(collecting(1));

            PaymentResultOutcome outcome = service().recordFailed(failed(UUID.randomUUID(), true));

            assertThat(outcome).isEqualTo(PaymentResultOutcome.POLICY_ENTERED_GRACE);
            PremiumSchedule saved = store.schedules.get(SCHEDULE_ID);
            assertThat(saved.status()).isEqualTo(ScheduleStatus.OVERDUE);
            assertThat(saved.nextAttemptAt()).isEqualTo(NOW.plus(Duration.ofDays(1)));
            assertThat(store.policies.get(POLICY_ID).status()).isEqualTo(PolicyStatus.GRACE);
            assertThat(store.history).singleElement()
                    .satisfies(h -> assertThat(h.reason()).contains("Kỳ 9").contains("INSUFFICIENT_FUNDS"));
            assertThat(store.writes).allMatch(w -> w.startsWith("1:"));
        }

        @Test
        void shouldNotScheduleAutomaticRetryForNonRetryableFailure() {
            store.with(policy(PolicyStatus.ACTIVE)).with(collecting(1));

            service().recordFailed(failed(UUID.randomUUID(), false));

            assertThat(store.schedules.get(SCHEDULE_ID).nextAttemptAt()).isNull();
            assertThat(store.schedules.get(SCHEDULE_ID).status()).isEqualTo(ScheduleStatus.OVERDUE);
        }

        @Test
        @DisplayName("Thất bại khi kỳ nợ cũ nhất đã quá ân hạn: hợp đồng LAPSED")
        void shouldLapsePolicyWhenOldestArrearIsPastGrace() {
            // Kỳ 9 đến hạn 15/11, ân hạn 30 ngày; thất bại lúc 17/12 giờ Việt Nam
            Instant late = Instant.parse("2026-12-17T01:00:00Z");
            store.with(policy(PolicyStatus.GRACE)).with(collecting(4));

            assertThat(service(late).recordFailed(failed(UUID.randomUUID(), true)))
                    .isEqualTo(PaymentResultOutcome.POLICY_LAPSED);
            assertThat(store.policies.get(POLICY_ID).status()).isEqualTo(PolicyStatus.LAPSED);
            assertThat(store.schedules.get(SCHEDULE_ID).nextAttemptAt()).isNull();
        }

        @Test
        void shouldKeepRetryScheduleWhenManualRecollectionOfOverdueInstallmentFails() {
            Instant retryAt = NOW.plus(Duration.ofHours(10));
            store.with(policy(PolicyStatus.GRACE))
                    .with(schedule(ScheduleStatus.OVERDUE).collectAttempts(1).nextAttemptAt(retryAt).build());

            assertThat(service().recordFailed(failed(UUID.randomUUID(), true))).isEqualTo(PaymentResultOutcome.APPLIED);
            assertThat(store.schedules.get(SCHEDULE_ID).nextAttemptAt()).isEqualTo(retryAt);
        }

        @Test
        @DisplayName("Thất bại đến sau khi kỳ đã PAID: bỏ qua, không đổi gì ngoài inbox")
        void shouldIgnoreFailureForPaidInstallment() {
            store.with(policy(PolicyStatus.ACTIVE)).with(collecting(1));
            service().recordSucceeded(succeeded(UUID.randomUUID(), UUID.randomUUID()));

            assertThat(service().recordFailed(failed(UUID.randomUUID(), true)))
                    .isEqualTo(PaymentResultOutcome.IGNORED_STALE_FAILURE);
            assertThat(store.schedules.get(SCHEDULE_ID).status()).isEqualTo(ScheduleStatus.PAID);
            assertThat(store.policies.get(POLICY_ID).status()).isEqualTo(PolicyStatus.ACTIVE);
        }
    }

    @Nested
    class Inconsistent {

        @Test
        @DisplayName("Sai số tiền: lỗi dữ liệu (→ DLT), không ghi gì, kể cả inbox")
        void shouldRejectAmountMismatchAndRollBackInbox() {
            store.with(policy(PolicyStatus.ACTIVE)).with(collecting(1));
            RecordPaymentSucceededCommand wrongAmount = new RecordPaymentSucceededCommand(UUID.randomUUID(),
                    PAYMENT_ID, POLICY_ID, SCHEDULE_ID, 9, Money.of("400000", "VND"), "AUTO_DEBIT", NOW);

            assertThatThrownBy(() -> service().recordSucceeded(wrongAmount))
                    .isInstanceOf(InconsistentPaymentResultException.class)
                    .hasMessageContaining("400000");
            assertThat(store.inbox).isEmpty();
            assertThat(store.schedules.get(SCHEDULE_ID).status()).isEqualTo(ScheduleStatus.COLLECTING);
        }

        @Test
        void shouldRejectUnknownInstallment() {
            store.with(policy(PolicyStatus.ACTIVE));

            assertThatThrownBy(() -> service().recordFailed(failed(UUID.randomUUID(), true)))
                    .isInstanceOf(InconsistentPaymentResultException.class);
        }

        @Test
        void shouldRejectInstallmentOfAnotherPolicy() {
            UUID otherPolicy = UUID.randomUUID();
            store.with(policy(PolicyStatus.ACTIVE)).with(collecting(1));
            RecordPaymentSucceededCommand cmd = new RecordPaymentSucceededCommand(UUID.randomUUID(), PAYMENT_ID,
                    otherPolicy, SCHEDULE_ID, 9, Money.of("500000", "VND"), "AUTO_DEBIT", NOW);
            store.with(com.insurbank.policy.domain.model.Policy.restore(otherPolicy, "SK-OTHER", "CUS-O", "ACCTKN-O",
                    PolicyStatus.ACTIVE, 30, 0L, NOW));

            assertThatThrownBy(() -> service().recordSucceeded(cmd))
                    .isInstanceOf(InconsistentPaymentResultException.class)
                    .hasMessageContaining("không thuộc hợp đồng");
        }
    }
}
