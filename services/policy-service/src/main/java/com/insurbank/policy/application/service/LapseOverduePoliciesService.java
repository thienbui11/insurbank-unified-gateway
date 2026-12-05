package com.insurbank.policy.application.service;

import com.insurbank.policy.application.port.in.LapseOverduePoliciesUseCase;
import com.insurbank.policy.application.port.out.PolicyPersistencePort;
import com.insurbank.policy.application.port.out.PremiumSchedulePersistencePort;
import com.insurbank.policy.domain.model.GracePeriodRule;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PolicyStatus;
import com.insurbank.policy.domain.model.PremiumSchedule;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Job hằng ngày: hợp đồng {@code GRACE} có kỳ nợ đã quá ân hạn → {@code LAPSED} (ADR-0014).
 *
 * <p>Cần job riêng vì {@code PaymentResultConsumer} chỉ xét ân hạn khi có sự kiện: kỳ thất bại với lỗi không thử lại
 * được (tài khoản đóng) sẽ không còn sự kiện nào nữa, hợp đồng sẽ nằm ở {@code GRACE} mãi nếu không có job này.
 *
 * <p>Một transaction cho mỗi hợp đồng, khóa dòng {@code policy} như consumer: nếu khách vừa trả kỳ nợ thì một trong
 * hai đợi bên kia commit rồi quyết định trên dữ liệu mới, không bao giờ cho mất hiệu lực một hợp đồng vừa trả đủ.
 */
public class LapseOverduePoliciesService implements LapseOverduePoliciesUseCase {

    static final String CHANGED_BY = "system:lapse-job";

    private static final Logger log = LoggerFactory.getLogger(LapseOverduePoliciesService.class);

    private final PolicyPersistencePort policies;
    private final PremiumSchedulePersistencePort schedules;
    private final GracePeriodRule rule;
    private final Clock clock;
    private final TransactionOperations tx;
    private final TransactionOperations readTx;
    private final int batchSize;

    public LapseOverduePoliciesService(
            PolicyPersistencePort policies,
            PremiumSchedulePersistencePort schedules,
            GracePeriodRule rule,
            Clock clock,
            TransactionOperations tx,
            TransactionOperations readTx,
            int batchSize) {
        this.policies = Objects.requireNonNull(policies);
        this.schedules = Objects.requireNonNull(schedules);
        this.rule = Objects.requireNonNull(rule);
        this.clock = Objects.requireNonNull(clock);
        this.tx = Objects.requireNonNull(tx);
        this.readTx = Objects.requireNonNull(readTx);
        if (batchSize < 1) {
            throw new IllegalArgumentException("batchSize phải >= 1");
        }
        this.batchSize = batchSize;
    }

    @Override
    public LapseRunResult lapseExpiredGracePolicies() {
        Instant now = clock.instant();
        int examined = 0;
        int lapsed = 0;
        int errors = 0;
        UUID after = PolicyPersistencePort.FIRST_PAGE;
        while (true) {
            UUID cursor = after;
            List<UUID> candidates = readTx.execute(
                    s -> policies.findGracePoliciesPastGrace(rule.businessDate(now), cursor, batchSize));
            if (candidates == null || candidates.isEmpty()) {
                break;
            }
            for (UUID policyId : candidates) {
                examined++;
                try {
                    if (Boolean.TRUE.equals(tx.execute(s -> lapseIfExpired(policyId, now)))) {
                        lapsed++;
                    }
                } catch (RuntimeException e) {
                    // Một hợp đồng lỗi không chặn cả lượt; ngày mai job xét lại
                    errors++;
                    log.warn("Không xét được mất hiệu lực cho hợp đồng {}: {}", policyId, e.toString());
                }
            }
            if (candidates.size() < batchSize) {
                break;
            }
            after = candidates.getLast();
        }
        if (lapsed > 0 || errors > 0) {
            log.info("Job mất hiệu lực: xét {}, LAPSED {}, lỗi {}", examined, lapsed, errors);
        }
        return new LapseRunResult(examined, lapsed, errors);
    }

    /** Kiểm tra lại sau khi khóa: bộ lọc SQL chỉ là ứng viên, dữ liệu có thể đã đổi từ lúc đọc. */
    private boolean lapseIfExpired(UUID policyId, Instant now) {
        Policy policy = policies.lockById(policyId).orElse(null);
        if (policy == null || policy.status() != PolicyStatus.GRACE) {
            return false;
        }
        List<PremiumSchedule> arrears = schedules.findInArrears(policyId);
        if (arrears.isEmpty()) {
            return false;
        }
        PremiumSchedule oldest = arrears.getFirst();
        if (!rule.graceExpired(oldest.dueDate(), policy.gracePeriodDays(), now)) {
            return false;
        }
        policies.apply(policy.lapse(
                "Quá ân hạn " + policy.gracePeriodDays() + " ngày từ kỳ " + oldest.installmentNo()
                        + " (đến hạn " + oldest.dueDate() + ")",
                CHANGED_BY,
                now));
        log.info("Hợp đồng {} → LAPSED (kỳ nợ cũ nhất: kỳ {}, đến hạn {})",
                policyId, oldest.installmentNo(), oldest.dueDate());
        return true;
    }
}
