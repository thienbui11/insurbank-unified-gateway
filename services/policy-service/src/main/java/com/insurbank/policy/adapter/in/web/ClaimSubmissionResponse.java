package com.insurbank.policy.adapter.in.web;

import com.fasterxml.jackson.annotation.JsonRawValue;
import com.insurbank.policy.adapter.in.web.ClaimDecisionResponse.Amount;
import com.insurbank.policy.application.port.in.GetClaimSubmissionQuery.View;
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
 * {@code invoice} chỉ nêu mức tin cậy và mã claim trùng, không nêu số hóa đơn hay dấu vân tay (ADR-0017).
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
        InvoiceView invoice,
        AssessmentView assessment,
        String reviewedBy,
        Instant decidedAt,
        ClaimDecisionResponse decision,
        Instant createdAt,
        Instant updatedAt) {

    /** @param duplicateOfClaimId claim khác đã được chi bằng hóa đơn này, {@code null} nếu không trùng */
    record InvoiceView(String check, String duplicateOfClaimId) {}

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

    static ClaimSubmissionResponse of(View view) {
        ClaimSubmission s = view.submission();
        Claim claim = view.claim();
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
                s.invoice() == null ? null : new InvoiceView(s.invoice().check().name(), view.duplicateOfClaimId()),
                AssessmentView.of(s.assessment()),
                s.reviewedBy(),
                s.decidedAt(),
                claim == null ? null : ClaimDecisionResponse.of(claim),
                s.createdAt(),
                s.updatedAt());
    }
}
