package com.insurbank.policy.application.service;

import com.insurbank.policy.application.command.PaymentRef;
import com.insurbank.policy.application.command.RecordPaymentFailedCommand;
import com.insurbank.policy.application.command.RecordPaymentSucceededCommand;
import com.insurbank.policy.application.port.in.InconsistentPaymentResultException;
import com.insurbank.policy.application.port.in.PaymentResultOutcome;
import com.insurbank.policy.application.port.in.RecordPaymentResultUseCase;
import com.insurbank.policy.application.port.out.InboxPort;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * {@code PaymentResultConsumer}: ghi nhận kết quả thu phí vào kỳ phí và hợp đồng, MỘT transaction cho mỗi sự kiện.
 *
 * <pre>
 * INSERT processed_event (inbox)          → đã có: DUPLICATE_EVENT, dừng
 * SELECT policy ... FOR UPDATE            → tuần tự hóa mọi quyết định trên cùng hợp đồng
 * đối chiếu kỳ phí (hợp đồng, số kỳ, số tiền) → lệch: InconsistentPaymentResultException → DLT
 * cập nhật kỳ phí + trạng thái hợp đồng + policy_status_history
 * COMMIT
 * </pre>
 *
 * <p>Inbox cùng transaction với thay đổi (ADR-0005, ADR-0011): rollback thì inbox cũng rollback, lần giao lại làm lại
 * từ đầu. Optimistic lock trên kỳ phí bắt trường hợp {@code DuePremiumJob} vừa đổi kỳ đó: lỗi xung đột nổi lên,
 * consumer giao lại sự kiện và lần sau đọc trạng thái mới.
 */
public class RecordPaymentResultService implements RecordPaymentResultUseCase {

    static final String CHANGED_BY = "system:payment-result";

    private static final Logger log = LoggerFactory.getLogger(RecordPaymentResultService.class);

    private final PolicyPersistencePort policies;
    private final PremiumSchedulePersistencePort schedules;
    private final InboxPort inbox;
    private final GracePeriodRule rule;
    private final Clock clock;
    private final TransactionOperations tx;

    public RecordPaymentResultService(
            PolicyPersistencePort policies,
            PremiumSchedulePersistencePort schedules,
            InboxPort inbox,
            GracePeriodRule rule,
            Clock clock,
            TransactionOperations tx) {
        this.policies = Objects.requireNonNull(policies);
        this.schedules = Objects.requireNonNull(schedules);
        this.inbox = Objects.requireNonNull(inbox);
        this.rule = Objects.requireNonNull(rule);
        this.clock = Objects.requireNonNull(clock);
        this.tx = Objects.requireNonNull(tx);
    }

    @Override
    public PaymentResultOutcome recordSucceeded(RecordPaymentSucceededCommand command) {
        return tx.execute(status -> {
            if (!inbox.markProcessed(command.eventId())) {
                return PaymentResultOutcome.DUPLICATE_EVENT;
            }
            PaymentRef ref = command.ref();
            Policy policy = lockPolicy(ref);
            PremiumSchedule schedule = matchingSchedule(ref);
            Instant now = clock.instant();

            switch (schedule.status()) {
                case PAID -> {
                    if (schedule.isPaidBy(command.paymentId())) {
                        return PaymentResultOutcome.ALREADY_APPLIED;
                    }
                    log.error("TRỪ TIỀN HAI LẦN: kỳ {} đã được payment {} trả, nay thêm payment {} (cần hoàn tiền)",
                            schedule.id(), schedule.lastPaymentId(), command.paymentId());
                    return PaymentResultOutcome.DOUBLE_PAYMENT_DETECTED;
                }
                case CANCELLED -> {
                    schedules.update(schedule.recordPaymentAfterCancellation(command.paymentId(), now));
                    log.warn("Payment {} thu cho kỳ đã hủy {} (hợp đồng {}): cần hoàn tiền",
                            command.paymentId(), schedule.id(), policy.id());
                    return PaymentResultOutcome.PAID_ON_CANCELLED_INSTALLMENT;
                }
                default -> schedules.update(schedule.markPaid(command.paymentId(), command.completedAt(), now));
            }

            if (!policy.status().collectsPremium()) {
                // Tiền đã thu là sự thật, kỳ vẫn ghi PAID; khôi phục hiệu lực là thủ tục riêng, không tự động
                log.warn("Payment {} thu kỳ {} của hợp đồng {} đang {}: cần vận hành xem xét",
                        command.paymentId(), schedule.id(), policy.id(), policy.status());
                return PaymentResultOutcome.PAID_ON_INACTIVE_POLICY;
            }
            if (policy.status() == PolicyStatus.GRACE && schedules.findInArrears(policy.id()).isEmpty()) {
                policies.apply(policy.reactivate(
                        "Đã thu đủ kỳ nợ (kỳ " + schedule.installmentNo() + ", payment " + command.paymentId() + ")",
                        CHANGED_BY,
                        now));
                return PaymentResultOutcome.POLICY_REACTIVATED;
            }
            return PaymentResultOutcome.APPLIED;
        });
    }

    @Override
    public PaymentResultOutcome recordFailed(RecordPaymentFailedCommand command) {
        return tx.execute(status -> {
            if (!inbox.markProcessed(command.eventId())) {
                return PaymentResultOutcome.DUPLICATE_EVENT;
            }
            PaymentRef ref = command.ref();
            Policy policy = lockPolicy(ref);
            PremiumSchedule schedule = matchingSchedule(ref);
            Instant now = clock.instant();

            switch (schedule.status()) {
                case COLLECTING -> {
                    Instant retryAt = rule.nextAttemptAfterFailure(
                                    schedule, command.retryable(), policy.gracePeriodDays(), now)
                            .orElse(null);
                    schedules.update(schedule.markOverdue(command.paymentId(), retryAt, now));
                    log.info("Kỳ {} thu thất bại ({}), lần {}: OVERDUE, thu lại {}",
                            schedule.id(), command.failureCode(), schedule.collectAttempts(),
                            retryAt == null ? "chỉ qua kênh thủ công" : "lúc " + retryAt);
                }
                case OVERDUE -> schedules.update(schedule.recordFailedRecollection(command.paymentId(), now));
                default -> {
                    // PAID (đã thu bằng kênh khác), SCHEDULED, CANCELLED: kết quả thất bại không còn ý nghĩa
                    log.warn("Bỏ qua PaymentFailed {} cho kỳ {} đang {}",
                            command.eventId(), schedule.id(), schedule.status());
                    return PaymentResultOutcome.IGNORED_STALE_FAILURE;
                }
            }

            if (!policy.status().collectsPremium()) {
                return PaymentResultOutcome.APPLIED;
            }
            PaymentResultOutcome outcome = PaymentResultOutcome.APPLIED;
            if (policy.status() == PolicyStatus.ACTIVE) {
                policy = policies.apply(policy.enterGrace(
                        "Kỳ " + schedule.installmentNo() + " thu thất bại: " + command.failureCode(), CHANGED_BY, now));
                outcome = PaymentResultOutcome.POLICY_ENTERED_GRACE;
            }
            if (graceExpired(policy, now)) {
                policies.apply(policy.lapse("Quá thời gian ân hạn " + policy.gracePeriodDays() + " ngày", CHANGED_BY, now));
                outcome = PaymentResultOutcome.POLICY_LAPSED;
            }
            return outcome;
        });
    }

    private boolean graceExpired(Policy policy, Instant now) {
        List<PremiumSchedule> arrears = schedules.findInArrears(policy.id());
        return !arrears.isEmpty()
                && rule.graceExpired(arrears.getFirst().dueDate(), policy.gracePeriodDays(), now);
    }

    private Policy lockPolicy(PaymentRef ref) {
        return policies.lockById(ref.policyId())
                .orElseThrow(() -> new InconsistentPaymentResultException(
                        ref.eventId(), "không có hợp đồng " + ref.policyId()));
    }

    /** Payment chỉ biết các id Policy đã gửi; lệch nghĩa là dữ liệu hỏng ở đâu đó, không được ghi nhận bừa. */
    private PremiumSchedule matchingSchedule(PaymentRef ref) {
        PremiumSchedule schedule = schedules.findById(ref.premiumScheduleId())
                .orElseThrow(() -> new InconsistentPaymentResultException(
                        ref.eventId(), "không có kỳ phí " + ref.premiumScheduleId()));
        if (!schedule.policyId().equals(ref.policyId())) {
            throw new InconsistentPaymentResultException(
                    ref.eventId(), "kỳ " + schedule.id() + " không thuộc hợp đồng " + ref.policyId());
        }
        if (schedule.installmentNo() != ref.installmentNo()) {
            throw new InconsistentPaymentResultException(
                    ref.eventId(), "kỳ " + schedule.id() + " là kỳ số " + schedule.installmentNo()
                            + ", sự kiện ghi " + ref.installmentNo());
        }
        // Money chuẩn hóa scale 2 nên equals tương đương compareTo, và so cả đơn vị tiền
        if (!schedule.amount().equals(ref.amount())) {
            throw new InconsistentPaymentResultException(
                    ref.eventId(), "số tiền " + ref.amount() + " khác phí kỳ " + schedule.amount());
        }
        return schedule;
    }
}
