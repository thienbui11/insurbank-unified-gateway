package com.insurbank.policy.application.service;

import com.insurbank.policy.application.port.out.ClaimLimitPersistencePort;
import com.insurbank.policy.application.port.out.ClaimPersistencePort;
import com.insurbank.policy.application.port.out.ClaimSubmissionPersistencePort;
import com.insurbank.policy.application.port.out.InboxPort;
import com.insurbank.policy.application.port.out.OutboxPort;
import com.insurbank.policy.application.port.out.PolicyPersistencePort;
import com.insurbank.policy.application.port.out.PremiumSchedulePersistencePort;
import com.insurbank.policy.domain.event.ClaimApproved;
import com.insurbank.policy.domain.event.PremiumDue;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.BenefitLimitRule;
import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimIntake;
import com.insurbank.policy.domain.model.ClaimLimit;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.domain.model.GracePeriodRule;
import com.insurbank.policy.domain.model.InvoiceFingerprint;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PolicyCoverage;
import com.insurbank.policy.domain.model.PolicyStatusChange;
import com.insurbank.policy.domain.model.PolicyTransition;
import com.insurbank.policy.domain.model.PremiumSchedule;
import com.insurbank.policy.domain.model.ReviewQueue;
import com.insurbank.policy.domain.model.RequestKey;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
        implements PolicyPersistencePort,
                PremiumSchedulePersistencePort,
                ClaimPersistencePort,
                ClaimLimitPersistencePort,
                ClaimSubmissionPersistencePort,
                OutboxPort,
                InboxPort,
                TransactionOperations {

    final Map<UUID, Policy> policies = new LinkedHashMap<>();
    final Map<UUID, PremiumSchedule> schedules = new LinkedHashMap<>();
    final List<PremiumDue> outbox = new ArrayList<>();
    final List<PolicyStatusChange> history = new ArrayList<>();
    final Set<UUID> inbox = new HashSet<>();
    final Map<UUID, PolicyCoverage> coverages = new LinkedHashMap<>();
    /** {@code productCode + "/" + benefit} → cấu hình hạn mức. */
    final Map<String, BenefitLimitRule> rules = new LinkedHashMap<>();
    /** {@code policyId/benefit/periodStart} → hạn mức đã dùng. */
    final Map<String, ClaimLimit> claimLimits = new LinkedHashMap<>();
    final List<Claim> claims = new ArrayList<>();
    final List<ClaimApproved> claimEvents = new ArrayList<>();
    /** {@code policyId} → {@code product.rules_version} (không có = sản phẩm chưa có bộ điều khoản). */
    final Map<UUID, String> rulesVersions = new LinkedHashMap<>();
    /** Hồ sơ nộp qua web theo id, kèm token giữ của job (nếu có). */
    final Map<UUID, ClaimSubmission> submissions = new LinkedHashMap<>();
    final Map<UUID, UUID> leases = new LinkedHashMap<>();
    final Map<UUID, Instant> leaseUntil = new LinkedHashMap<>();
    /** Lịch sử hồ sơ: {@code claimId from→to by reason}. */
    final List<String> submissionHistory = new ArrayList<>();
    /** Đặt để giả lập ghi outbox lỗi, tức sau khi đã lưu claim và trừ hạn mức. */
    RuntimeException claimEventFailure;
    /** Chạy ngay trước INSERT claim, VD để giả lập transaction khác vừa commit claim dùng cùng hóa đơn. */
    Runnable beforeClaimInsert = () -> {};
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

    InMemoryPolicyStore with(PolicyCoverage coverage) {
        coverages.put(coverage.policyId(), coverage);
        return this;
    }

    InMemoryPolicyStore with(String productCode, BenefitLimitRule rule) {
        rules.put(productCode + "/" + rule.benefit(), rule);
        return this;
    }

    InMemoryPolicyStore with(ClaimLimit limit) {
        claimLimits.put(limitKey(limit), limit);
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
    public Optional<PolicyCoverage> findCoverage(UUID policyId) {
        return Optional.ofNullable(coverages.get(policyId));
    }

    @Override
    public Optional<ClaimIntake> findClaimIntake(UUID policyId) {
        Policy policy = policies.get(policyId);
        PolicyCoverage coverage = coverages.get(policyId);
        if (policy == null || coverage == null) {
            return Optional.empty();
        }
        return Optional.of(new ClaimIntake(coverage, policy.status(), policy.debitAccountRef(),
                rulesVersions.get(policyId)));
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

    // ------------------------------------------------------------------ claim, claim_limit

    @Override
    public Optional<Claim> findByRequestKey(RequestKey requestKey) {
        return claims.stream().filter(c -> c.sameRequestKey(requestKey)).findFirst();
    }

    @Override
    public Optional<Claim> findByClaimId(String claimId) {
        return claims.stream().filter(c -> c.claimId().equals(claimId)).findFirst();
    }

    @Override
    public Optional<Claim> findApprovedByInvoice(InvoiceFingerprint invoice) {
        return claims.stream().filter(c -> c.isApproved() && invoice.equals(c.invoice())).findFirst();
    }

    @Override
    public boolean insert(Claim claim) {
        beforeClaimInsert.run();
        // Giống hai unique của V5
        if (findByClaimId(claim.claimId()).isPresent() || findByRequestKey(claim.requestKey()).isPresent()) {
            throw new IllegalStateException("unique violation: claim " + claim.claimId());
        }
        // Giống uq_claim_approved_per_invoice (V7) với ON CONFLICT DO NOTHING
        if (claim.isApproved() && claim.invoice() != null && findApprovedByInvoice(claim.invoice()).isPresent()) {
            return false;
        }
        claims.add(claim);
        recordWrite("claim " + claim.claimId() + " " + claim.status());
        return true;
    }

    @Override
    public Optional<BenefitLimitRule> findRule(String productCode, Benefit benefit) {
        return Optional.ofNullable(rules.get(productCode + "/" + benefit));
    }

    @Override
    public ClaimLimit openIfAbsent(ClaimLimit fresh) {
        ClaimLimit stored = claimLimits.get(limitKey(fresh));
        if (stored != null) {
            return stored;
        }
        ClaimLimit saved = new ClaimLimit(fresh.policyId(), fresh.benefit(), fresh.period(), fresh.limit(),
                fresh.used(), 0L);
        claimLimits.put(limitKey(saved), saved);
        recordWrite("claim_limit open " + fresh.benefit() + " " + fresh.period().start());
        return saved;
    }

    @Override
    public ClaimLimit update(ClaimLimit limit) {
        ClaimLimit stored = claimLimits.get(limitKey(limit));
        if (stored == null || !stored.version().equals(limit.version())) {
            throw new IllegalStateException("optimistic lock: claim_limit " + limitKey(limit));
        }
        ClaimLimit saved = new ClaimLimit(limit.policyId(), limit.benefit(), limit.period(), limit.limit(),
                limit.used(), limit.version() + 1);
        claimLimits.put(limitKey(saved), saved);
        recordWrite("claim_limit used " + limit.used().amount().toPlainString());
        return saved;
    }

    @Override
    public Optional<ClaimLimit> findLimit(UUID policyId, Benefit benefit, LocalDate periodStart) {
        return Optional.ofNullable(claimLimits.get(policyId + "/" + benefit + "/" + periodStart));
    }

    // ------------------------------------------------------------------ ClaimSubmissionPersistencePort

    @Override
    public Optional<ClaimSubmission> findSubmissionByRequestKey(String clientId, String idempotencyKey) {
        return submissions.values().stream()
                .filter(s -> s.requestKey().clientId().equals(clientId)
                        && s.requestKey().idempotencyKey().equals(idempotencyKey))
                .findFirst();
    }

    @Override
    public Optional<ClaimSubmission> findSubmission(String claimId) {
        return submissions.values().stream().filter(s -> s.claimId().equals(claimId)).findFirst();
    }

    @Override
    public Optional<ClaimSubmission> findSubmissionByReviewKey(String clientId, String idempotencyKey) {
        return submissions.values().stream()
                .filter(s -> s.reviewKey() != null && s.reviewKey().clientId().equals(clientId)
                        && s.reviewKey().idempotencyKey().equals(idempotencyKey))
                .findFirst();
    }

    @Override
    public ReviewQueue findAwaitingReview(String reviewer, int limit) {
        throw new UnsupportedOperationException("Hàng chờ là một câu SQL: kiểm bằng ReviewQueueIT");
    }

    @Override
    public Optional<ClaimSubmission> lockSubmission(String claimId) {
        if (currentTx == 0) {
            throw new IllegalStateException("Khóa hồ sơ ngoài transaction");
        }
        return findSubmission(claimId);
    }

    @Override
    public Optional<ClaimSubmission> insertIfAbsent(ClaimSubmission submission) {
        if (findSubmissionByRequestKey(submission.requestKey().clientId(), submission.requestKey().idempotencyKey())
                .isPresent()) {
            return Optional.empty();
        }
        ClaimSubmission saved = submission.withVersion(0L);
        submissions.put(saved.id(), saved);
        recordWrite("submission insert " + saved.claimId());
        submissionHistory.add(saved.claimId() + " null→" + saved.status() + " by " + saved.submittedBy());
        return Optional.of(saved);
    }

    @Override
    public Optional<Leased> leaseNextDue(Instant now, UUID leaseToken, Instant until) {
        Optional<ClaimSubmission> due = submissions.values().stream()
                .filter(s -> s.status().isDue() && !s.nextAttemptAt().isAfter(now))
                .filter(s -> !leaseUntil.containsKey(s.id()) || !leaseUntil.get(s.id()).isAfter(now))
                .min(Comparator.comparing(ClaimSubmission::nextAttemptAt));
        due.ifPresent(s -> {
            leases.put(s.id(), leaseToken);
            leaseUntil.put(s.id(), until);
        });
        return due.map(s -> new Leased(s, leaseToken));
    }

    @Override
    public Optional<ClaimSubmission> saveLeased(
            ClaimSubmission updated, ClaimSubmissionStatus from, UUID leaseToken, Change change) {
        if (!Objects.equals(leases.get(updated.id()), leaseToken)) {
            return Optional.empty();
        }
        leases.remove(updated.id());
        leaseUntil.remove(updated.id());
        return Optional.of(store(updated, from, change));
    }

    @Override
    public ClaimSubmission save(ClaimSubmission updated, ClaimSubmissionStatus from, Change change) {
        ClaimSubmission stored = submissions.get(updated.id());
        if (stored == null || !Objects.equals(stored.version(), updated.version())) {
            throw new IllegalStateException("optimistic lock: claim_submission " + updated.claimId());
        }
        return store(updated, from, change);
    }

    private ClaimSubmission store(ClaimSubmission updated, ClaimSubmissionStatus from, Change change) {
        ClaimSubmission saved = updated.withVersion(updated.version() + 1);
        submissions.put(saved.id(), saved);
        recordWrite("submission " + saved.claimId() + " " + saved.status());
        if (from != saved.status()) {
            submissionHistory.add(saved.claimId() + " " + from + "→" + saved.status() + " by " + change.changedBy()
                    + (change.reason() == null ? "" : " " + change.reason()));
        }
        return saved;
    }

    static String limitKey(ClaimLimit limit) {
        return limit.policyId() + "/" + limit.benefit() + "/" + limit.period().start();
    }

    // ------------------------------------------------------------------ OutboxPort, InboxPort

    @Override
    public void append(ClaimApproved event) {
        if (claimEventFailure != null) {
            throw claimEventFailure;
        }
        claimEvents.add(event);
        recordWrite("outbox ClaimApproved " + event.claimId());
    }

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
            Set<UUID> inbox,
            Map<String, ClaimLimit> claimLimits,
            List<Claim> claims,
            List<ClaimApproved> claimEvents,
            Map<UUID, ClaimSubmission> submissions,
            List<String> submissionHistory) {

        Snapshot(InMemoryPolicyStore s) {
            this(new LinkedHashMap<>(s.policies), new LinkedHashMap<>(s.schedules), new ArrayList<>(s.outbox),
                    new ArrayList<>(s.history), new HashSet<>(s.inbox), new LinkedHashMap<>(s.claimLimits),
                    new ArrayList<>(s.claims), new ArrayList<>(s.claimEvents), new LinkedHashMap<>(s.submissions),
                    new ArrayList<>(s.submissionHistory));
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
            s.claimLimits.clear();
            s.claimLimits.putAll(claimLimits);
            s.claims.clear();
            s.claims.addAll(claims);
            s.claimEvents.clear();
            s.claimEvents.addAll(claimEvents);
            s.submissions.clear();
            s.submissions.putAll(submissions);
            s.submissionHistory.clear();
            s.submissionHistory.addAll(submissionHistory);
        }
    }
}
