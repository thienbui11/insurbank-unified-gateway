package com.insurbank.policy.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.policy.application.command.RecordPaymentFailedCommand;
import com.insurbank.policy.application.command.RecordPaymentSucceededCommand;
import com.insurbank.policy.application.port.in.InconsistentPaymentResultException;
import com.insurbank.policy.application.port.in.LapseOverduePoliciesUseCase;
import com.insurbank.policy.application.port.in.PaymentResultOutcome;
import com.insurbank.policy.application.port.in.RecordPaymentResultUseCase;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.support.AbstractPolicyIT;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Kết quả thu phí và job mất hiệu lực trên PostgreSQL thật (inbox, optimistic lock, lịch sử trạng thái). */
class PaymentResultIT extends AbstractPolicyIT {

    private static final ZoneId VN = ZoneId.of("Asia/Ho_Chi_Minh");

    @Autowired
    RecordPaymentResultUseCase results;

    @Autowired
    LapseOverduePoliciesUseCase lapseJob;

    private static RecordPaymentSucceededCommand succeeded(UUID eventId, UUID paymentId, UUID policy, UUID schedule) {
        return new RecordPaymentSucceededCommand(eventId, paymentId, policy, schedule, 1, Money.of(PREMIUM, "VND"),
                "AUTO_DEBIT", Instant.now());
    }

    private static RecordPaymentFailedCommand failed(UUID policy, UUID schedule, boolean retryable) {
        return new RecordPaymentFailedCommand(UUID.randomUUID(), UUID.randomUUID(), policy, schedule, 1,
                Money.of(PREMIUM, "VND"), "AUTO_DEBIT", "INSUFFICIENT_FUNDS", retryable, Instant.now());
    }

    private int historyRows(UUID policy, String to) {
        return count("SELECT count(*) FROM policy.policy_status_history WHERE policy_id = ? AND to_status = ?",
                policy, to);
    }

    @Test
    @DisplayName("Thất bại → OVERDUE + GRACE; thu lại thành công → PAID + ACTIVE; lịch sử đủ hai bước")
    void shouldGoThroughGraceAndBackToActive() {
        LocalDate today = LocalDate.now(VN);
        UUID policy = insertPolicy("ACTIVE", 30);
        UUID schedule = insertSchedule(policy, 1, today, "COLLECTING", 1, null);

        assertThat(results.recordFailed(failed(policy, schedule, true)))
                .isEqualTo(PaymentResultOutcome.POLICY_ENTERED_GRACE);
        assertThat(scheduleStatus(schedule)).isEqualTo("OVERDUE");
        assertThat(jdbc.queryForObject(
                        "SELECT next_attempt_at FROM policy.premium_schedule WHERE id = ?", java.sql.Timestamp.class,
                        schedule).toInstant())
                .isAfter(Instant.now().plus(Duration.ofHours(23)));
        assertThat(policyStatus(policy)).isEqualTo("GRACE");

        // Job thu lại: OVERDUE → COLLECTING (lần 2), rồi Payment báo thành công
        jdbc.update("UPDATE policy.premium_schedule SET status = 'COLLECTING', collect_attempts = 2, "
                + "next_attempt_at = NULL, version = version + 1 WHERE id = ?", schedule);
        UUID paymentId = UUID.randomUUID();
        assertThat(results.recordSucceeded(succeeded(UUID.randomUUID(), paymentId, policy, schedule)))
                .isEqualTo(PaymentResultOutcome.POLICY_REACTIVATED);

        assertThat(scheduleStatus(schedule)).isEqualTo("PAID");
        assertThat(jdbc.queryForObject("SELECT last_payment_id FROM policy.premium_schedule WHERE id = ?", UUID.class,
                schedule)).isEqualTo(paymentId);
        assertThat(policyStatus(policy)).isEqualTo("ACTIVE");
        assertThat(historyRows(policy, "GRACE")).isEqualTo(1);
        assertThat(historyRows(policy, "ACTIVE")).isEqualTo(1);
    }

    @Test
    @DisplayName("10 lần giao lặp đồng thời cùng một PaymentSucceeded: xử lý đúng một lần (inbox)")
    void shouldApplyConcurrentRedeliveriesOfSameEventOnce() throws Exception {
        UUID policy = insertPolicy("GRACE", 30);
        UUID schedule = insertSchedule(policy, 1, LocalDate.now(VN), "COLLECTING", 2, null);
        RecordPaymentSucceededCommand command = succeeded(UUID.randomUUID(), UUID.randomUUID(), policy, schedule);

        int threads = 10;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<PaymentResultOutcome>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return results.recordSucceeded(command);
                }));
            }
            start.countDown();
            List<PaymentResultOutcome> outcomes = new ArrayList<>();
            for (Future<PaymentResultOutcome> f : futures) {
                outcomes.add(f.get(30, TimeUnit.SECONDS));
            }
            assertThat(outcomes).containsOnlyOnce(PaymentResultOutcome.POLICY_REACTIVATED);
            assertThat(outcomes).filteredOn(o -> o == PaymentResultOutcome.DUPLICATE_EVENT).hasSize(threads - 1);
        }
        assertThat(historyRows(policy, "ACTIVE")).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM policy.processed_event WHERE event_id = ?", command.eventId()))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("Sự kiện sai số tiền: lỗi dữ liệu, inbox cũng rollback (để DLT phát lại được sau khi sửa)")
    void shouldRollBackInboxWhenEventIsInconsistent() {
        UUID policy = insertPolicy("ACTIVE", 30);
        UUID schedule = insertSchedule(policy, 1, LocalDate.now(VN), "COLLECTING", 1, null);
        RecordPaymentSucceededCommand wrong = new RecordPaymentSucceededCommand(UUID.randomUUID(), UUID.randomUUID(),
                policy, schedule, 1, Money.of("1", "VND"), "AUTO_DEBIT", Instant.now());

        assertThatThrownBy(() -> results.recordSucceeded(wrong)).isInstanceOf(InconsistentPaymentResultException.class);
        assertThat(count("SELECT count(*) FROM policy.processed_event WHERE event_id = ?", wrong.eventId())).isZero();
        assertThat(scheduleStatus(schedule)).isEqualTo("COLLECTING");
    }

    @Test
    @DisplayName("Job mất hiệu lực: GRACE quá ân hạn → LAPSED; hợp đồng còn trong ân hạn giữ nguyên")
    void shouldLapseOnlyPoliciesPastGrace() {
        LocalDate today = LocalDate.now(VN);
        UUID expired = insertPolicy("GRACE", 30);
        insertSchedule(expired, 1, today.minusDays(31), "OVERDUE", 1, null);
        UUID lastDay = insertPolicy("GRACE", 30);
        insertSchedule(lastDay, 1, today.minusDays(30), "OVERDUE", 1, null);
        UUID retrying = insertPolicy("GRACE", 10);
        insertSchedule(retrying, 1, today.minusDays(11), "COLLECTING", 3, null);

        LapseOverduePoliciesUseCase.LapseRunResult result = lapseJob.lapseExpiredGracePolicies();

        assertThat(result.errors()).isZero();
        assertThat(policyStatus(expired)).isEqualTo("LAPSED");
        assertThat(policyStatus(retrying)).isEqualTo("LAPSED");
        assertThat(policyStatus(lastDay)).isEqualTo("GRACE");
        assertThat(jdbc.queryForObject(
                        "SELECT changed_by FROM policy.policy_status_history WHERE policy_id = ? AND to_status = 'LAPSED'",
                        String.class, expired))
                .isEqualTo("system:lapse-job");
    }
}
