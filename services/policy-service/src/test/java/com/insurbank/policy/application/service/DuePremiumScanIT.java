package com.insurbank.policy.application.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.policy.application.port.in.ScanDuePremiumsUseCase.DueScanResult;
import com.insurbank.policy.application.port.out.IdGenerator;
import com.insurbank.policy.application.port.out.OutboxPort;
import com.insurbank.policy.application.port.out.PremiumSchedulePersistencePort;
import com.insurbank.policy.support.AbstractPolicyIT;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** DuePremiumJob trên PostgreSQL thật: SKIP LOCKED chia việc giữa nhiều pod, outbox cùng commit với COLLECTING. */
class DuePremiumScanIT extends AbstractPolicyIT {

    private static final LocalDate DUE = LocalDate.of(2026, 11, 15);

    @Autowired
    PremiumSchedulePersistencePort schedules;

    @Autowired
    OutboxPort outbox;

    @Autowired
    IdGenerator ids;

    @Autowired
    Clock clock;

    @Autowired
    PlatformTransactionManager txManager;

    /** Mỗi "pod" là một instance service riêng, lô nhỏ để các pod tranh nhau cùng tập kỳ phí. */
    private ScanDuePremiumsService pod(int batchSize) {
        return new ScanDuePremiumsService(
                schedules, outbox, ids, clock, new TransactionTemplate(txManager), batchSize, 1000);
    }

    private int outboxRowsFor(UUID scheduleId) {
        return count("""
                SELECT count(*) FROM policy.outbox_event
                WHERE event_type = 'PremiumDue' AND payload->>'premiumScheduleId' = ?
                """, scheduleId.toString());
    }

    @Test
    @DisplayName("8 pod quét cùng lúc 40 kỳ đến hạn: mỗi kỳ đúng một PremiumDue, lần thu 1")
    void shouldPublishEachDueInstallmentExactlyOnceAcrossConcurrentPods() throws Exception {
        Instant dueAt = Instant.now().minus(Duration.ofMinutes(5));
        List<UUID> due = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            UUID policy = insertPolicy("ACTIVE", 30);
            due.add(insertSchedule(policy, 1, DUE, "SCHEDULED", 0, dueAt));
        }

        int pods = 8;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<DueScanResult>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(pods)) {
            for (int i = 0; i < pods; i++) {
                ScanDuePremiumsService pod = pod(3);
                results.add(pool.submit(() -> {
                    start.await();
                    return pod.publishDuePremiums();
                }));
            }
            start.countDown();
            int total = 0;
            for (Future<DueScanResult> r : results) {
                total += r.get(60, TimeUnit.SECONDS).published();
            }
            // Các pod có thể nhặt cả kỳ của test khác đang chạy; ít nhất phải đủ 40 kỳ của test này
            assertThat(total).isGreaterThanOrEqualTo(40);
        }

        for (UUID id : due) {
            assertThat(scheduleStatus(id)).isEqualTo("COLLECTING");
            assertThat(outboxRowsFor(id)).as("PremiumDue của kỳ %s", id).isEqualTo(1);
            assertThat(jdbc.queryForObject(
                            "SELECT collect_attempts FROM policy.premium_schedule WHERE id = ?", Integer.class, id))
                    .isEqualTo(1);
        }
    }

    @Test
    @DisplayName("Không phát cho kỳ chưa đến hạn, hợp đồng LAPSED / chưa phát hành, kỳ OVERDUE không có lịch thu lại")
    void shouldOnlyPublishDueInstallmentsOfPoliciesInForce() {
        Instant past = Instant.now().minus(Duration.ofMinutes(1));
        UUID active = insertPolicy("ACTIVE", 30);
        UUID future = insertSchedule(active, 1, DUE, "SCHEDULED", 0, Instant.now().plus(Duration.ofHours(1)));
        UUID manualOnly = insertSchedule(active, 2, DUE, "OVERDUE", 1, null);
        UUID ofLapsed = insertSchedule(insertPolicy("LAPSED", 30), 1, DUE, "OVERDUE", 2, past);
        UUID ofPending = insertSchedule(insertPolicy("PENDING_ISSUE", 30), 1, DUE, "SCHEDULED", 0, past);
        UUID retry = insertSchedule(insertPolicy("GRACE", 30), 1, DUE, "OVERDUE", 1, past);

        pod(200).publishDuePremiums();

        assertThat(List.of(future, manualOnly, ofLapsed, ofPending)).allSatisfy(id -> {
            assertThat(outboxRowsFor(id)).isZero();
            assertThat(scheduleStatus(id)).isIn("SCHEDULED", "OVERDUE");
        });
        assertThat(scheduleStatus(retry)).isEqualTo("COLLECTING");
        assertThat(jdbc.queryForObject(
                        "SELECT payload->>'collectAttempt' FROM policy.outbox_event WHERE payload->>'premiumScheduleId' = ?",
                        String.class, retry.toString()))
                .isEqualTo("2");
    }

    @Test
    @DisplayName("Hợp đồng đang bị consumer khóa: job bỏ qua kỳ đó ngay (không chờ), lượt sau mới phát")
    void shouldSkipInstallmentWhosePolicyIsLockedWithoutWaiting() throws Exception {
        UUID policy = insertPolicy("ACTIVE", 30);
        UUID schedule = insertSchedule(policy, 1, DUE, "SCHEDULED", 0, Instant.now().minusSeconds(60));
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        try (ExecutorService pool = Executors.newSingleThreadExecutor()) {
            Future<?> holder = pool.submit(() -> new TransactionTemplate(txManager).executeWithoutResult(s -> {
                jdbc.queryForObject("SELECT id FROM policy.policy WHERE id = ? FOR NO KEY UPDATE", UUID.class, policy);
                locked.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

            long startNanos = System.nanoTime();
            pod(200).publishDuePremiums();
            assertThat(Duration.ofNanos(System.nanoTime() - startNanos)).isLessThan(Duration.ofSeconds(5));
            assertThat(scheduleStatus(schedule)).isEqualTo("SCHEDULED");

            release.countDown();
            holder.get(10, TimeUnit.SECONDS);
        }

        pod(200).publishDuePremiums();
        assertThat(scheduleStatus(schedule)).isEqualTo("COLLECTING");
        assertThat(outboxRowsFor(schedule)).isEqualTo(1);
    }
}
