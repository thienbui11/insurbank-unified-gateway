package com.insurbank.policy.application.service;

import com.insurbank.policy.application.port.in.GetClaimOcrQuery;
import com.insurbank.policy.application.port.in.GetClaimSubmissionQuery;
import com.insurbank.policy.application.port.in.GetReviewQueueQuery;
import com.insurbank.policy.application.port.out.ClaimPersistencePort;
import com.insurbank.policy.application.port.out.ClaimSubmissionPersistencePort;
import com.insurbank.policy.application.port.out.ExternalServiceUnavailableException;
import com.insurbank.policy.application.port.out.InvoiceOcrPort;
import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.ReviewQueue;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * Tra cứu hồ sơ cho trang web: hồ sơ + dòng quyết định tiền, và kết quả OCR đọc thẳng từ AI (Policy không lưu JSON
 * OCR). Đọc thường, không transaction: hai bảng được ghi cùng một transaction nên dòng {@code claim} luôn có khi hồ sơ
 * đã {@code APPROVED}/{@code REJECTED} có trừ hạn mức.
 */
public class ClaimSubmissionQueryService implements GetClaimSubmissionQuery, GetClaimOcrQuery, GetReviewQueueQuery {

    /** Đủ cho một màn hình. Quyết định xong hồ sơ đầu thì hồ sơ kế tiếp tự lên, nên không cần phân trang. */
    static final int REVIEW_QUEUE_LIMIT = 50;

    private static final Duration DEFAULT_RETRY_AFTER = Duration.ofSeconds(5);

    private final ClaimSubmissionPersistencePort submissions;
    private final ClaimPersistencePort claims;
    private final InvoiceOcrPort ocr;

    public ClaimSubmissionQueryService(
            ClaimSubmissionPersistencePort submissions, ClaimPersistencePort claims, InvoiceOcrPort ocr) {
        this.submissions = Objects.requireNonNull(submissions);
        this.claims = Objects.requireNonNull(claims);
        this.ocr = Objects.requireNonNull(ocr);
    }

    @Override
    public Optional<View> findByClaimId(String claimId) {
        return submissions.findSubmission(claimId)
                .map(s -> new View(s, claims.findByClaimId(s.claimId()).orElse(null), duplicateOf(s)));
    }

    private String duplicateOf(ClaimSubmission submission) {
        if (submission.invoice() == null || submission.invoice().fingerprint() == null) {
            return null;
        }
        return claims.findApprovedByInvoice(submission.invoice().fingerprint())
                .map(Claim::claimId)
                .filter(owner -> !owner.equals(submission.claimId()))
                .orElse(null);
    }

    @Override
    public ReviewQueue awaitingReview(String reviewer) {
        return submissions.findAwaitingReview(reviewer, REVIEW_QUEUE_LIMIT);
    }

    @Override
    public Result ocr(String claimId) {
        Optional<ClaimSubmission> submission = submissions.findSubmission(claimId);
        if (submission.isEmpty()) {
            return new Result.ClaimNotFound();
        }
        try {
            return ocr.document(submission.get().ocrJobId())
                    .<Result>map(doc -> doc.purged() ? new Result.Purged() : new Result.Found(doc.json()))
                    .orElseGet(Result.Missing::new);
        } catch (ExternalServiceUnavailableException e) {
            return new Result.Unavailable(e.retryAfter() != null ? e.retryAfter() : DEFAULT_RETRY_AFTER);
        }
    }
}
