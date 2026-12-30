package com.insurbank.policy.application.port.in;

import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.domain.model.ReviewRefusal;

public sealed interface ReviewClaimResult {

    /** @param claim dòng quyết định tiền; {@code null} khi người duyệt từ chối */
    record Decided(ClaimSubmission submission, Claim claim, boolean replayed) implements ReviewClaimResult {}

    record NotFound() implements ReviewClaimResult {}

    record NotAwaitingReview(ClaimSubmissionStatus status) implements ReviewClaimResult {}

    record KeyReused() implements ReviewClaimResult {}

    /** Người gọi chính là người nộp hồ sơ (bốn mắt, ADR-0022). */
    record SelfReview() implements ReviewClaimResult {}

    /** Luật của người duyệt (SIU, trần, thiếu số). */
    record Refused(ReviewRefusal refusal) implements ReviewClaimResult {}

    /** Lõi duyệt chi từ chối (VD hợp đồng đã mất hiệu lực trong lúc chờ duyệt). */
    record PolicyRefused(ClaimRefusal refusal, String detail) implements ReviewClaimResult {}
}
