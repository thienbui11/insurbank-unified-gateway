package com.insurbank.policy.application.service;

import static com.insurbank.policy.domain.model.PolicyFixtures.NOW;
import static com.insurbank.policy.domain.model.PolicyFixtures.policy;
import static com.insurbank.policy.domain.model.PolicyFixtures.schedule;
import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.policy.application.port.in.ScanDuePremiumsUseCase.DueScanResult;
import com.insurbank.policy.domain.event.PremiumDue;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PolicyStatus;
import com.insurbank.policy.domain.model.PremiumSchedule;
import com.insurbank.policy.domain.model.ScheduleStatus;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class ScanDuePremiumsServiceTest {

    private final InMemoryPolicyStore store = new InMemoryPolicyStore();
    private final AtomicLong seq = new AtomicLong();
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private ScanDuePremiumsService service(int batchSize, int maxBatches) {
        return new ScanDuePremiumsService(
                store, store, () -> new UUID(0xE, seq.incrementAndGet()), clock, store, batchSize, maxBatches);
    }

    @Test
    @DisplayName("Đổi kỳ sang COLLECTING và ghi outbox PremiumDue trong cùng một transaction")
    void shouldMoveToCollectingAndAppendOutboxInSameTransaction() {
        Policy policy = policy(PolicyStatus.ACTIVE);
        PremiumSchedule due = schedule(ScheduleStatus.SCHEDULED).nextAttemptAt(NOW.minusSeconds(60)).build();
        store.with(policy).with(due);

        DueScanResult result = service(10, 5).publishDuePremiums();

        assertThat(result).isEqualTo(new DueScanResult(1, 0));
        PremiumSchedule saved = store.schedules.get(due.id());
        assertThat(saved.status()).isEqualTo(ScheduleStatus.COLLECTING);
        assertThat(saved.collectAttempts()).isEqualTo(1);

        PremiumDue event = store.outbox.getFirst();
        assertThat(event.premiumScheduleId()).isEqualTo(due.id());
        assertThat(event.collectAttempt()).isEqualTo(1);
        assertThat(event.occurredAt()).isEqualTo(NOW);
        assertThat(store.writes).containsExactly("1:schedule " + due.id() + " COLLECTING", "1:outbox " + due.id());
    }

    @Test
    void shouldSkipFutureInstallmentsAndInstallmentsOfLapsedPolicies() {
        Policy active = policy(PolicyStatus.ACTIVE);
        Policy lapsed = Policy.restore(UUID.randomUUID(), "SK-LAPSED", "CUS-L", "ACCTKN-L", PolicyStatus.LAPSED, 30, 0L,
                NOW);
        PremiumSchedule future = schedule(ScheduleStatus.SCHEDULED).nextAttemptAt(NOW.plusSeconds(1)).build();
        PremiumSchedule ofLapsed = schedule(ScheduleStatus.OVERDUE)
                .id(UUID.randomUUID()).policyId(lapsed.id()).collectAttempts(1).nextAttemptAt(NOW).build();
        store.with(active).with(lapsed).with(future).with(ofLapsed);

        assertThat(service(10, 5).publishDuePremiums().published()).isZero();
        assertThat(store.outbox).isEmpty();
    }

    @Test
    @DisplayName("Kỳ đang bị pod khác khóa thì bỏ qua, không phát trùng")
    void shouldNotTouchInstallmentLockedByAnotherPod() {
        PremiumSchedule due = schedule(ScheduleStatus.SCHEDULED).nextAttemptAt(NOW).build();
        store.with(policy(PolicyStatus.ACTIVE)).with(due);
        store.lockedElsewhere.add(due.id());

        assertThat(service(10, 5).publishDuePremiums().published()).isZero();
        assertThat(store.schedules.get(due.id()).status()).isEqualTo(ScheduleStatus.SCHEDULED);
    }

    @Test
    void shouldProcessFullBatchesUntilQueueIsDrainedEachInOwnTransaction() {
        store.with(policy(PolicyStatus.ACTIVE));
        for (int i = 1; i <= 5; i++) {
            store.with(schedule(ScheduleStatus.SCHEDULED)
                    .id(UUID.randomUUID()).installmentNo(i).nextAttemptAt(NOW.minusSeconds(i)).build());
        }

        DueScanResult result = service(2, 10).publishDuePremiums();

        assertThat(result.published()).isEqualTo(5);
        assertThat(store.outbox).hasSize(5);
        assertThat(store.txCount).isEqualTo(3); // 2 + 2 + 1
    }

    @Test
    void shouldStopAtMaxBatchesPerRun() {
        store.with(policy(PolicyStatus.ACTIVE));
        for (int i = 1; i <= 5; i++) {
            store.with(schedule(ScheduleStatus.SCHEDULED)
                    .id(UUID.randomUUID()).installmentNo(i).nextAttemptAt(NOW).build());
        }

        assertThat(service(2, 1).publishDuePremiums().published()).isEqualTo(2);
    }

    @Test
    @DisplayName("Retry kỳ OVERDUE: lần thu mới, Payment nhận khóa idempotency mới")
    void shouldPublishRetryOfOverdueInstallmentAsNextAttempt() {
        PremiumSchedule overdue = schedule(ScheduleStatus.OVERDUE).collectAttempts(2).nextAttemptAt(NOW).build();
        store.with(policy(PolicyStatus.GRACE)).with(overdue);

        service(10, 1).publishDuePremiums();

        assertThat(store.outbox.getFirst().collectAttempt()).isEqualTo(3);
    }
}
