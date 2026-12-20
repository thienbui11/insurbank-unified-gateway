package com.insurbank.policy.application.service;

import com.insurbank.policy.application.command.ApproveClaimCommand;
import com.insurbank.policy.application.port.in.ApproveClaimResult;
import com.insurbank.policy.application.port.in.ApproveClaimResult.AlreadyDecided;
import com.insurbank.policy.application.port.in.ApproveClaimResult.Decided;
import com.insurbank.policy.application.port.in.ApproveClaimResult.KeyReused;
import com.insurbank.policy.application.port.in.ApproveClaimResult.Refused;
import com.insurbank.policy.application.port.in.ClaimRefusal;
import com.insurbank.policy.application.port.out.ClaimLimitPersistencePort;
import com.insurbank.policy.application.port.out.ClaimPersistencePort;
import com.insurbank.policy.application.port.out.IdGenerator;
import com.insurbank.policy.application.port.out.OutboxPort;
import com.insurbank.policy.application.port.out.PolicyPersistencePort;
import com.insurbank.policy.domain.event.ClaimApproved;
import com.insurbank.policy.domain.model.ApprovalChannel;
import com.insurbank.policy.domain.model.BenefitLimitRule;
import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimAdjudication;
import com.insurbank.policy.domain.model.ClaimLimit;
import com.insurbank.policy.domain.model.LimitCharge;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.Policy;
import com.insurbank.policy.domain.model.PolicyCoverage;
import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lõi duyệt chi của 9a, chạy trong transaction bên gọi đã mở: khóa {@code policy} → kiểm hợp đồng → lấy/mở
 * {@code claim_limit} → {@code approved = min(đề xuất, hạn mức còn lại)} → {@code INSERT claim} → outbox
 * {@code ClaimApproved}.
 *
 * <p>Tách khỏi {@link ApproveClaimService} để dùng chung ba đường: API duyệt 9a (tự mở transaction), job xử lý hồ sơ
 * nộp qua web (Tuần 10, tự duyệt kênh AUTO, cùng transaction với lưu kết quả thẩm định) và người duyệt (kênh MANUAL,
 * cùng transaction với đổi trạng thái hồ sơ). Một chỗ quyết định tiền, ba bên gọi: luật hạn mức không bị chép ba lần.
 *
 * <p>Kiểm lại quyền theo Fraud Score ở đây dù bên gọi đã kiểm: lõi là chốt chặn cuối trước khi trừ hạn mức.
 */
public class ClaimDecisionCore {

    private static final Logger log = LoggerFactory.getLogger(ClaimDecisionCore.class);

    private final PolicyPersistencePort policies;
    private final ClaimPersistencePort claims;
    private final ClaimLimitPersistencePort limits;
    private final OutboxPort outbox;
    private final IdGenerator ids;
    private final Clock clock;

    public ClaimDecisionCore(
            PolicyPersistencePort policies,
            ClaimPersistencePort claims,
            ClaimLimitPersistencePort limits,
            OutboxPort outbox,
            IdGenerator ids,
            Clock clock) {
        this.policies = Objects.requireNonNull(policies);
        this.claims = Objects.requireNonNull(claims);
        this.limits = Objects.requireNonNull(limits);
        this.outbox = Objects.requireNonNull(outbox);
        this.ids = Objects.requireNonNull(ids);
        this.clock = Objects.requireNonNull(clock);
    }

    /**
     * Quyết định trong transaction bên gọi đang mở: khóa dòng {@code policy} giữ tới khi bên gọi commit. Không mở hay
     * commit transaction nào; gọi ngoài transaction thì {@code lockById} không khóa được gì (lỗi lập trình).
     */
    public ApproveClaimResult decide(ApproveClaimCommand command) {
        Optional<Refused> notPermitted = checkChannel(command);
        if (notPermitted.isPresent()) {
            return notPermitted.get();
        }
        Optional<Policy> locked = policies.lockById(command.policyId());
        if (locked.isEmpty()) {
            return new Refused(ClaimRefusal.POLICY_NOT_FOUND, "Không có hợp đồng này");
        }
        Policy policy = locked.get();

        // Sau khóa: request đồng thời cùng claimId hoặc cùng khóa idempotency trên hợp đồng này đã commit xong
        Optional<Claim> sameClaim = claims.findByClaimId(command.claimId());
        if (sameClaim.isPresent()) {
            Claim existing = sameClaim.get();
            return existing.sameRequestKey(command.requestKey())
                    ? replay(existing, command)
                    : new AlreadyDecided(existing);
        }
        Optional<Claim> sameKey = claims.findByRequestKey(command.requestKey());
        if (sameKey.isPresent()) {
            return replay(sameKey.get(), command);
        }

        if (!policy.status().inForce()) {
            return new Refused(ClaimRefusal.POLICY_NOT_IN_FORCE, "Hợp đồng đang " + policy.status());
        }
        PolicyCoverage coverage = policies.findCoverage(policy.id())
                .orElseThrow(() -> new IllegalStateException("Hợp đồng " + policy.id() + " thiếu thông tin sản phẩm"));
        if (!coverage.covers(command.eventDate())) {
            return new Refused(ClaimRefusal.EVENT_OUTSIDE_COVERAGE, "Ngày sự kiện ngoài thời hạn hợp đồng");
        }
        if (command.benefit().lineOfBusiness() != coverage.lineOfBusiness()) {
            return new Refused(ClaimRefusal.BENEFIT_NOT_COVERED, "Quyền lợi không thuộc nghiệp vụ của hợp đồng");
        }
        Optional<BenefitLimitRule> rule = limits.findRule(coverage.productCode(), command.benefit());
        if (rule.isEmpty()) {
            // Thiếu cấu hình không được hiểu là không giới hạn
            return new Refused(ClaimRefusal.BENEFIT_NOT_COVERED, "Sản phẩm chưa cấu hình hạn mức cho quyền lợi này");
        }
        Optional<Money> annualLimit = rule.get().annualLimit(coverage.sumInsured());
        if (!command.proposed().sameCurrencyAs(coverage.sumInsured())
                || annualLimit.filter(l -> !l.sameCurrencyAs(command.proposed())).isPresent()) {
            return new Refused(ClaimRefusal.CURRENCY_MISMATCH, "Đơn vị tiền khác đơn vị tiền của hợp đồng");
        }

        Optional<ClaimLimit> limit = annualLimit.map(amount -> limits.openIfAbsent(ClaimLimit.open(
                policy.id(), command.benefit(), coverage.policyYearOf(command.eventDate()), amount)));
        ClaimAdjudication adjudication = ClaimAdjudication.decide(
                command.aiDecision(), command.proposed(), limit.map(ClaimLimit::remaining));
        LimitCharge charge = null;
        if (limit.isPresent()) {
            ClaimLimit current = limit.get();
            if (adjudication.approved().isPositive()) {
                current = limits.update(current.consume(adjudication.approved()));
            }
            charge = new LimitCharge(current.period().start(), current.remaining());
        }

        Claim claim = new Claim(
                ids.newId(),
                command.claimId(),
                policy.id(),
                command.benefit(),
                command.eventDate(),
                command.requestKey(),
                command.claimed(),
                command.proposed(),
                adjudication,
                charge,
                command.citedClauses(),
                command.fraudScore(),
                command.assessmentId(),
                command.channel().approvedBy(command.approverSubject()),
                // TIMESTAMPTZ lưu tới micro giây: cắt trước để lần gửi lại trả đúng giá trị của lần đầu
                clock.instant().truncatedTo(ChronoUnit.MICROS));
        claims.insert(claim);
        if (claim.isApproved()) {
            outbox.append(ClaimApproved.of(ids.newId(), claim, policy));
        }
        log.info("Claim {} của hợp đồng {}: {} {} (đề xuất {}, kênh {})", claim.claimId(), policy.id(),
                claim.status(), claim.approved(), command.proposed(), command.channel());
        return new Decided(claim, false);
    }

    /** Quyền theo Fraud Score: từ 60 không ai duyệt (SIU), kênh AUTO chỉ dưới 30. */
    static Optional<Refused> checkChannel(ApproveClaimCommand command) {
        if (ApprovalChannel.requiresSiu(command.fraudScore())) {
            return Optional.of(new Refused(ClaimRefusal.SIU_REFERRAL_REQUIRED,
                    "Hồ sơ có Fraud Score từ ngưỡng SIU, phải chuyển điều tra, không duyệt chi"));
        }
        if (!command.channel().permits(command.fraudScore())) {
            return Optional.of(new Refused(ClaimRefusal.MANUAL_APPROVAL_REQUIRED,
                    "Kênh tự động chỉ duyệt hồ sơ Fraud Score dưới 30, hồ sơ này cần người duyệt"));
        }
        return Optional.empty();
    }

    static ApproveClaimResult replay(Claim stored, ApproveClaimCommand command) {
        return stored.requestKey().requestHash().equals(command.requestKey().requestHash())
                ? new Decided(stored, true)
                : new KeyReused();
    }
}
