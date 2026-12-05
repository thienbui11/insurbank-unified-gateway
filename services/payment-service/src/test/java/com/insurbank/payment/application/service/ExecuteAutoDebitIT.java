package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.in.AutoDebitResult;
import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.application.port.out.LockNotAcquiredException;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.PaymentStatus;
import com.insurbank.payment.support.AbstractPaymentIT;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Auto-debit end-to-end với PostgreSQL và Redis thật: Redis lock, inbox, partial unique index, optimistic lock, ngân
 * hàng giả lập {@code FOR UPDATE}, outbox. Đây là bằng chứng cho yêu cầu số 1: không bao giờ trừ tiền hai lần.
 */
class ExecuteAutoDebitIT extends AbstractPaymentIT {

    private static final String PREMIUM = "250000";
    private static final UUID POLICY_ID = UUID.randomUUID();

    @Autowired
    private ExecuteAutoDebitUseCase useCase;

    @Test
    @DisplayName("Một sự kiện bị giao 50 lần cùng lúc: đúng 1 payment SUCCEEDED, số dư bị trừ đúng 1 lần")
    void fiftyConcurrentDeliveriesOfSameEventChargeExactlyOnce() throws Exception {
        String account = openAccount("1000000", "ACTIVE");
        ExecuteAutoDebitCommand command = command(UUID.randomUUID(), UUID.randomUUID(), 1, account);

        int threads = 50;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<AutoDebitResult>> futures = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return executeLikeKafka(command);
                }));
            }
            start.countDown(); // thả cả 50 luồng cùng lúc
            List<AutoDebitResult> results = new ArrayList<>();
            for (Future<AutoDebitResult> f : futures) {
                results.add(f.get(60, TimeUnit.SECONDS));
            }

            UUID paymentId = results.getFirst().paymentId();
            assertThat(results).allSatisfy(r -> assertThat(r.paymentId()).isEqualTo(paymentId));
            assertThat(results).filteredOn(r -> !r.replayed()).hasSize(1);
        }

        UUID scheduleId = command.premiumScheduleId();
        assertThat(count("SELECT count(*) FROM payment.payment WHERE premium_schedule_id = ?", scheduleId))
                .as("chỉ một payment cho kỳ phí")
                .isEqualTo(1);
        assertThat(statusOf(scheduleId)).isEqualTo("SUCCEEDED");
        assertThat(balanceOf(account)).as("trừ đúng một lần").isEqualByComparingTo("750000");
        assertThat(count(
                        "SELECT count(*) FROM mock_core_bank.ledger_entry le JOIN mock_core_bank.account a"
                                + " ON a.id = le.account_id WHERE a.account_ref = ?",
                        account))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM payment.processed_event WHERE event_id = ?", command.eventId()))
                .as("inbox ghi đúng một lần")
                .isEqualTo(1);
        assertThat(outboxEvents(scheduleId)).containsExactly("PaymentSucceeded");
        assertThat(history(scheduleId)).containsExactly("null>PENDING", "PENDING>PROCESSING", "PROCESSING>SUCCEEDED");
    }

    @Test
    @DisplayName("Hết tiền → FAILED + PaymentFailed(retryable); lần thu sau (attempt 2) tạo payment mới và thành công")
    void insufficientFundsFailsThenNextAttemptSucceeds() {
        String account = openAccount("100000", "ACTIVE");
        UUID scheduleId = UUID.randomUUID();
        ExecuteAutoDebitCommand firstAttempt = command(UUID.randomUUID(), scheduleId, 1, account);

        AutoDebitResult first = useCase.execute(firstAttempt);

        assertThat(first.status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(first.failureCode()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(balanceOf(account)).isEqualByComparingTo("100000");
        assertThat(outboxEvents(scheduleId)).containsExactly("PaymentFailed");
        assertThat(jdbc.queryForObject(
                        "SELECT payload ->> 'retryable' FROM payment.outbox_event WHERE payload ->> 'premiumScheduleId' = ?",
                        String.class,
                        scheduleId.toString()))
                .isEqualTo("true");

        // Sự kiện cũ bị giao lặp: không gọi ngân hàng lần nữa
        AutoDebitResult replay = useCase.execute(firstAttempt);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.paymentId()).isEqualTo(first.paymentId());

        // Khách nạp tiền, Policy phát PremiumDue mới cho lần thu thứ 2
        topUp(account, "500000");
        AutoDebitResult second = useCase.execute(command(UUID.randomUUID(), scheduleId, 2, account));

        assertThat(second.status()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(second.paymentId()).isNotEqualTo(first.paymentId());
        assertThat(balanceOf(account)).isEqualByComparingTo("350000");
        assertThat(count("SELECT count(*) FROM payment.payment WHERE premium_schedule_id = ?", scheduleId))
                .isEqualTo(2);
    }

    @Test
    void blockedAccountFailsAsNonRetryable() {
        String account = openAccount("1000000", "FROZEN");
        UUID scheduleId = UUID.randomUUID();

        AutoDebitResult result = useCase.execute(command(UUID.randomUUID(), scheduleId, 1, account));

        assertThat(result.status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(result.failureCode()).isEqualTo("ACCOUNT_BLOCKED");
        assertThat(balanceOf(account)).isEqualByComparingTo("1000000");
        Map<String, Object> outbox = jdbc.queryForMap(
                "SELECT topic, aggregate_id, payload ->> 'retryable' AS retryable, payload ->> 'amount' AS amount"
                        + " FROM payment.outbox_event WHERE payload ->> 'premiumScheduleId' = ?",
                scheduleId.toString());
        assertThat(outbox)
                .containsEntry("topic", "insurbank.payment.failed.v1")
                .containsEntry("retryable", "false")
                .containsEntry("amount", "250000.00");
    }

    /** Lock bận thì use case không làm gì; Kafka giao lại message sau backoff. Test mô phỏng đúng hành vi đó. */
    private AutoDebitResult executeLikeKafka(ExecuteAutoDebitCommand command) throws InterruptedException {
        for (int delivery = 1; ; delivery++) {
            try {
                return useCase.execute(command);
            } catch (LockNotAcquiredException e) {
                if (delivery >= 20) {
                    throw e;
                }
                Thread.sleep(100);
            }
        }
    }

    private ExecuteAutoDebitCommand command(UUID eventId, UUID scheduleId, int attempt, String accountRef) {
        return ExecuteAutoDebitCommand.of(
                eventId, POLICY_ID, scheduleId, 1, attempt, "CUS-IT", accountRef, Money.of(PREMIUM, "VND"));
    }

    private String statusOf(UUID scheduleId) {
        return jdbc.queryForObject(
                "SELECT status FROM payment.payment WHERE premium_schedule_id = ?", String.class, scheduleId);
    }

    private List<String> outboxEvents(UUID scheduleId) {
        return jdbc.queryForList(
                "SELECT event_type FROM payment.outbox_event WHERE payload ->> 'premiumScheduleId' = ?"
                        + " ORDER BY created_at",
                String.class,
                scheduleId.toString());
    }

    private List<String> history(UUID scheduleId) {
        return jdbc.queryForList(
                """
                SELECT coalesce(h.from_status, 'null') || '>' || h.to_status
                FROM payment.payment_status_history h
                JOIN payment.payment p ON p.id = h.payment_id
                WHERE p.premium_schedule_id = ?
                ORDER BY h.id
                """,
                String.class,
                scheduleId);
    }
}
