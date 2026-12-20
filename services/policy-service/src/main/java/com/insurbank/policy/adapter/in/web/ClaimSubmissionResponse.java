package com.insurbank.policy.adapter.in.web;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.insurbank.policy.adapter.in.web.ClaimDecisionResponse.Amount;
import com.insurbank.policy.domain.model.Assessment;
import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimSubmission;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Một hồ sơ nộp qua web cho trang người nhập và người duyệt.
 *
 * <p>{@code assessment.report} là nguyên văn báo cáo AI đã lưu (lý do, tín hiệu gian lận, thư khách): trang web hiển
 * thị thẳng, Java không diễn giải lại. {@code decision} là dòng quyết định tiền ({@code policy.claim}) khi đã có.
 * Không có ảnh, không có JSON OCR (xem {@code GET /v1/claims/{claimId}/ocr}), không có tài khoản nhận tiền.
 */
record ClaimSubmissionResponse(
        String claimId,
        UUID policyId,
        String benefit,
        LocalDate eventDate,
        String invoiceType,
        String status,
        String submittedBy,
        int attempts,
        Instant nextAttemptAt,
        String failureCode,
        String rejectionReason,
        String behaviorStatus,
        AssessmentView assessment,
        String reviewedBy,
        Instant decidedAt,
        ClaimDecisionResponse decision,
        Instant createdAt,
        Instant updatedAt) {

    record AssessmentView(
            UUID assessmentId,
            String decision,
            Amount claimedAmount,
            Amount coveredAmount,
            Amount approvedAmount,
            Integer fraudScore,
            List<String> citedClauses,
            @JsonRawValue String report) {

        static AssessmentView of(Assessment a) {
            return a == null ? null : new AssessmentView(a.assessmentId(), a.decision().name(), Amount.of(a.claimed()),
                    Amount.of(a.covered()), Amount.of(a.approved()), a.fraudScore(), a.citedClauses(), a.rawJson());
        }
    }

    static ClaimSubmissionResponse of(ClaimSubmission s, Claim claim) {
        return new ClaimSubmissionResponse(
                s.claimId(),
                s.policyId(),
                s.benefit().name(),
                s.eventDate(),
                s.invoiceType().name(),
                s.status().name(),
                s.submittedBy(),
                s.attempts(),
                s.nextAttemptAt(),
                s.failureCode(),
                s.rejection() == null ? null : s.rejection().name(),
                s.behaviorStatus() == null ? null : s.behaviorStatus().name(),
                AssessmentView.of(s.assessment()),
                s.reviewedBy(),
                s.decidedAt(),
                claim == null ? null : ClaimDecisionResponse.of(claim),
                s.createdAt(),
                s.updatedAt());
    }
}
