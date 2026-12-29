package com.insurbank.policy.application.service;

import com.insurbank.policy.application.command.ApproveClaimCommand;
import com.insurbank.policy.application.command.ReviewClaimCommand;
import com.insurbank.policy.application.port.in.ApproveClaimResult;
import com.insurbank.policy.application.port.in.ReviewClaimResult;
import com.insurbank.policy.application.port.in.ReviewClaimUseCase;
import com.insurbank.policy.application.port.out.ClaimPersistencePort;
import com.insurbank.policy.application.port.out.ClaimSubmissionPersistencePort;
import com.insurbank.policy.application.port.out.ClaimSubmissionPersistencePort.Change;
import com.insurbank.policy.domain.model.ApprovalChannel;
import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.domain.model.RequestKey;
import com.insurbank.policy.domain.model.ReviewCheck;
import com.insurbank.policy.domain.model.SubmissionRejection;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionOperations;

/**
 * Người duyệt quyết định hồ sơ {@code AWAITING_REVIEW} (thiết kế Tuần 10, mục 5.4).
 *
 * <pre>
 * tìm hồ sơ theo khóa duyệt (client_id, Idempotency-Key)   → có: trả lại / KeyReused
 * kiểm sớm (không khóa): trạng thái, luật số tiền          → sai: 4xx, không mở transaction
 * BEGIN
 * SELECT claim_submission ... FOR UPDATE                    → hai người duyệt cùng lúc xếp hàng tại đây
 * tìm lại theo khóa duyệt, kiểm lại trạng thái và luật số tiền
 * APPROVE: ClaimDecisionCore kênh MANUAL (khóa policy → hạn mức → claim → outbox) → APPROVED | REJECTED hết hạn mức
 * REJECT : REJECTED, không trừ hạn mức
 * UPDATE claim_submission + lịch sử (người duyệt, số tiền, ghi chú)
 * COMMIT
 * </pre>
 *
 * <p>Thứ tự khóa: {@code claim_submission} rồi {@code policy}, giống job (UPDATE có điều kiện hạn giữ rồi mới gọi lõi),
 * nên hai đường không deadlock.
 */
public class ReviewClaimService implements ReviewClaimUseCase {

    private static final Logger log = LoggerFactory.getLogger(ReviewClaimService.class);

    private final ClaimSubmissionPersistencePort submissions;
    private final ClaimPersistencePort claims;
    private final ClaimDecisionCore core;
    private final Clock clock;
    private final TransactionOperations tx;

    public ReviewClaimService(
            ClaimSubmissionPersistencePort submissions,
            ClaimPersistencePort claims,
            ClaimDecisionCore core,
            Clock clock,
            TransactionOperations tx) {
        this.submissions = Objects.requireNonNull(submissions);
        this.claims = Objects.requireNonNull(claims);
        this.core = Objects.requireNonNull(core);
        this.clock = Objects.requireNonNull(clock);
        this.tx = Objects.requireNonNull(tx);
    }

    @Override
    public ReviewClaimResult review(ReviewClaimCommand command) {
        Optional<ReviewClaimResult> replay = replay(command);
        if (replay.isPresent()) {
            return replay.get();
        }
        Optional<ClaimSubmission> found = submissions.findSubmission(command.claimId());
        if (found.isEmpty()) {
            return new ReviewClaimResult.NotFound();
        }
        Optional<ReviewClaimResult> refused = check(found.get(), command);
        if (refused.isPresent()) {
            return refused.get();
        }
        return tx.execute(status -> decideLocked(command));
    }

    private ReviewClaimResult decideLocked(ReviewClaimCommand command) {
        ClaimSubmission locked = submissions.lockSubmission(command.claimId())
                .orElseThrow(() -> new IllegalStateException("Hồ sơ " + command.claimId() + " biến mất"));
        // Sau khóa: request đồng thời cùng khóa duyệt đã commit xong
        Optional<ReviewClaimResult> replay = replay(command);
        if (replay.isPresent()) {
            return replay.get();
        }
        Optional<ReviewClaimResult> refused = check(locked, command);
        if (refused.isPresent()) {
            return refused.get();
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        RequestKey key = command.requestKey();

        if (command.decision() == ReviewClaimCommand.Decision.REJECT) {
            ClaimSubmission rejected = submissions.save(
                    locked.reject(SubmissionRejection.REVIEWER_REJECTED, command.reviewer(), key, now),
                    locked.status(), new Change(command.reviewer(), command.note(), null));
            log.info("Hồ sơ {}: người duyệt từ chối", locked.claimId());
            return new ReviewClaimResult.Decided(rejected, null, false);
        }

        ReviewCheck.Approvable approvable =
                (ReviewCheck.Approvable) locked.assessment().checkReviewApproval(command.amount());
        ApproveClaimCommand approve = SubmissionClaimKeys.approveCommand(locked, approvable.amount(),
                approvable.decision(), ApprovalChannel.MANUAL, command.reviewer());
        return switch (core.decide(approve)) {
            case ApproveClaimResult.Decided decided -> {
                Claim claim = decided.claim();
                ClaimSubmission done = claim.isApproved()
                        ? locked.approve(command.reviewer(), key, now)
                        : locked.reject(SubmissionRejection.LIMIT_EXHAUSTED, command.reviewer(), key, now);
                ClaimSubmission saved = submissions.save(done, locked.status(),
                        new Change(command.reviewer(), command.note(), approvable.amount()));
                log.info("Hồ sơ {}: người duyệt chốt {}, Java duyệt {} ({})", locked.claimId(), approvable.amount(),
                        claim.approved(), claim.status());
                yield new ReviewClaimResult.Decided(saved, claim, false);
            }
            case ApproveClaimResult.Refused r -> new ReviewClaimResult.PolicyRefused(r.refusal(), r.detail());
            case ApproveClaimResult.AlreadyDecided a -> throw new IllegalStateException(
                    "Hồ sơ " + locked.claimId() + " chờ duyệt nhưng đã có claim từ nguồn khác");
            case ApproveClaimResult.KeyReused k -> throw new IllegalStateException(
                    "Hồ sơ " + locked.claimId() + " chờ duyệt nhưng đã có claim với nội dung khác");
        };
    }

    /** Bốn mắt, trạng thái và luật số tiền; không ghi gì. */
    private static Optional<ReviewClaimResult> check(ClaimSubmission submission, ReviewClaimCommand command) {
        if (!submission.canBeDecidedBy(command.reviewer())) {
            log.warn("Hồ sơ {}: người nộp gọi API duyệt hồ sơ của chính mình, từ chối", submission.claimId());
            return Optional.of(new ReviewClaimResult.SelfReview());
        }
        if (submission.status() != ClaimSubmissionStatus.AWAITING_REVIEW) {
            return Optional.of(new ReviewClaimResult.NotAwaitingReview(submission.status()));
        }
        if (command.decision() == ReviewClaimCommand.Decision.APPROVE
                && submission.assessment().checkReviewApproval(command.amount()) instanceof ReviewCheck.Refused r) {
            return Optional.of(new ReviewClaimResult.Refused(r.refusal()));
        }
        return Optional.empty();
    }

    private Optional<ReviewClaimResult> replay(ReviewClaimCommand command) {
        RequestKey key = command.requestKey();
        return submissions.findSubmissionByReviewKey(key.clientId(), key.idempotencyKey())
                .map(stored -> stored.reviewKey().requestHash().equals(key.requestHash())
                        ? new ReviewClaimResult.Decided(stored, claims.findByClaimId(stored.claimId()).orElse(null),
                                true)
                        : new ReviewClaimResult.KeyReused());
    }
}
