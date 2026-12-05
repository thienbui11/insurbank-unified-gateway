package com.insurbank.policy.application.service;

import com.insurbank.policy.application.port.out.InboxPort;
import com.insurbank.policy.application.port.out.OutboxPort;
import com.insurbank.policy.application.port.out.PolicyPersistencePort;
import com.insurbank.policy.application.port.out.PremiumSchedulePersistencePort;
import com.insurbank.policy.domain.event.PremiumDue;
import com.insurbank.policy.domain.model.GracePeriodRule;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PolicyStatusChange;
import com.insurbank.policy.domain.model.PolicyTransition;
import com.insurbank.policy.domain.model.PremiumSchedule;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Kho giả trong bộ nhớ cho mọi port ra của Policy, kèm transaction giả đánh số. Mỗi lần ghi nhớ số transaction để
 * test kiểm tra "cùng một commit". Transaction ném lỗi thì mọi thay đổi trong nó bị hoàn tác (giống rollback).
 */
final class InMemoryPolicyStore
        implements PolicyPersistencePort, PremiumSchedulePersistencePort, OutboxPort, InboxPort, TransactionOperations {

    final Map<UUID, Policy> policies = new LinkedHashMap<>();
    final Map<UUID, PremiumSchedule> schedules = new LinkedHashMap<>();
    final List<PremiumDue> outbox = new ArrayList<>();
    final List<PolicyStatusChange> history = new ArrayList<>();
    final Set<UUID> inbox = new HashSet<>();
    /** Thao tác ghi → số transaction chứa nó. */
    final List<String> writes = new ArrayList<>();
    /** Id kỳ phí giả lập bị transaction khác khóa (SKIP LOCKED bỏ qua). */
    final Set<UUID> lockedElsewhere = new HashSet<>();

    int txCount;
    private int currentTx;

    // ------------------------------------------------------------------ transaction

    @Override
    public <T> T execute(TransactionCallback<T> action) {
        Snapshot before = new Snapshot(this);
        currentTx = ++txCount;
        try {
            return action.doInTransaction(new SimpleTransactionStatus());
        } catch (RuntimeException e) {
            before.restore(this);
            throw e;
        } finally {
            currentTx = 0;
        }
    }

    private void recordWrite(String what) {
        if (currentTx == 0) {
            throw new IllegalStateException("Ghi ngoài transaction: " + what);
        }
        writes.add(currentTx + ":" + what);
    }

    // ------------------------------------------------------------------ dữ liệu mẫu

    InMemoryPolicyStore with(Policy policy) {
        policies.put(policy.id(), policy);
        return this;
    }

    InMemoryPolicyStore with(PremiumSchedule schedule) {
        schedules.put(schedule.id(), schedule);
        return this;
    }

    // ------------------------------------------------------------------ PolicyPersistencePort

    @Override
    public Optional<Policy> lockById(UUID policyId) {
        return Optional.ofNullable(policies.get(policyId));
    }

    @Override
    public Policy apply(PolicyTransition transition) {
        Policy stored = policies.get(transition.policy().id());
        if (!stored.version().equals(transition.policy().version())) {
            throw new IllegalStateException("optimistic lock: policy " + stored.id());
        }
        Policy p = transition.policy();
        Policy saved = Policy.restore(p.id(), p.policyNumber(), p.customerRef(), p.debitAccountRef(), p.status(),
                p.gracePeriodDays(), p.version() + 1, p.updatedAt());
        policies.put(saved.id(), saved);
        history.add(transition.change());
        recordWrite("policy " + p.status());
        return saved;
    }

    @Override
    public List<UUID> findGracePoliciesPastGrace(LocalDate today, UUID after, int limit) {
        // Bộ lọc thô giống SQL: GRACE + có kỳ nợ đã quá ân hạn
        return policies.values().stream()
                .filter(p -> p.status() == com.insurbank.policy.domain.model.PolicyStatus.GRACE)
                // So theo chuỗi hex = thứ tự uuid của PostgreSQL (UUID.compareTo của Java so sánh có dấu)
                .filter(p -> p.id().toString().compareTo(after.toString()) > 0)
                .filter(p -> findInArrears(p.id()).stream().anyMatch(
                        s -> GracePeriodRule.lastGraceDay(s.dueDate(), p.gracePeriodDays()).isBefore(today)))
                .map(Policy::id)
                .sorted(Comparator.comparing(UUID::toString))
                .limit(limit)
                .toList();
    }

    // ------------------------------------------------------------------ PremiumSchedulePersistencePort

    @Override
    public List<DueInstallment> claimDue(Instant now, int limit) {
        return schedules.values().stream()
                .filter(s -> s.isDue(now))
                .filter(s -> !lockedElsewhere.contains(s.id()))
                .filter(s -> policies.get(s.policyId()).status().collectsPremium())
                .sorted(Comparator.comparing(PremiumSchedule::nextAttemptAt))
                .limit(limit)
                .map(s -> new DueInstallment(s, policies.get(s.policyId())))
                .toList();
    }

    @Override
    public Optional<PremiumSchedule> findById(UUID scheduleId) {
        return Optional.ofNullable(schedules.get(scheduleId));
    }

    @Override
    public List<PremiumSchedule> findInArrears(UUID policyId) {
        return schedules.values().stream()
                .filter(s -> s.policyId().equals(policyId))
                .filter(PremiumSchedule::isInArrears)
                .sorted(Comparator.comparing(PremiumSchedule::dueDate))
                .toList();
    }

    @Override
    public PremiumSchedule update(PremiumSchedule schedule) {
        PremiumSchedule stored = schedules.get(schedule.id());
        if (!stored.version().equals(schedule.version())) {
            throw new IllegalStateException("optimistic lock: schedule " + schedule.id());
        }
        PremiumSchedule saved = PremiumSchedule.restore()
                .id(schedule.id())
                .policyId(schedule.policyId())
                .installmentNo(schedule.installmentNo())
                .dueDate(schedule.dueDate())
                .amount(schedule.amount())
                .status(schedule.status())
                .collectAttempts(schedule.collectAttempts())
                .nextAttemptAt(schedule.nextAttemptAt())
                .lastPaymentId(schedule.lastPaymentId())
                .paidAt(schedule.paidAt())
                .version(schedule.version() + 1)
                .updatedAt(schedule.updatedAt())
                .build();
        schedules.put(saved.id(), saved);
        recordWrite("schedule " + schedule.id() + " " + schedule.status());
        return saved;
    }

    // ------------------------------------------------------------------ OutboxPort, InboxPort

    @Override
    public void append(PremiumDue event) {
        outbox.add(event);
        recordWrite("outbox " + event.premiumScheduleId());
    }

    @Override
    public boolean markProcessed(UUID eventId) {
        boolean first = inbox.add(eventId);
        if (first) {
            recordWrite("inbox " + eventId);
        }
        return first;
    }

    /** Bản chụp để hoàn tác khi transaction lỗi. */
    private record Snapshot(
            Map<UUID, Policy> policies,
            Map<UUID, PremiumSchedule> schedules,
            List<PremiumDue> outbox,
            List<PolicyStatusChange> history,
            Set<UUID> inbox) {

        Snapshot(InMemoryPolicyStore s) {
            this(new LinkedHashMap<>(s.policies), new LinkedHashMap<>(s.schedules), new ArrayList<>(s.outbox),
                    new ArrayList<>(s.history), new HashSet<>(s.inbox));
        }

        void restore(InMemoryPolicyStore s) {
            s.policies.clear();
            s.policies.putAll(policies);
            s.schedules.clear();
            s.schedules.putAll(schedules);
            s.outbox.clear();
            s.outbox.addAll(outbox);
            s.history.clear();
            s.history.addAll(history);
            s.inbox.clear();
            s.inbox.addAll(inbox);
        }
    }
}
