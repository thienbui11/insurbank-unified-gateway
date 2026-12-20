package com.insurbank.policy.domain.model;

import java.util.EnumSet;
import java.util.Set;

/**
 * Vòng đời hồ sơ nộp qua web ({@code claim_submission.status}, CHECK ở V6).
 *
 * <pre>
 * OCR_PENDING ──OCR xong, thẩm định xong──▶ AWAITING_REVIEW ──người duyệt / tự duyệt──▶ APPROVED | REJECTED
 *      │  └──OCR xong, thẩm định phải hẹn lại──▶ ASSESSING ──▶ AWAITING_REVIEW
 *      └──────────── lỗi không thử lại được / hết lượt ────────────▶ FAILED
 * </pre>
 *
 * Tự duyệt đi qua {@code AWAITING_REVIEW} trong bộ nhớ rồi tới {@code APPROVED} trong cùng transaction, nên DB không bao
 * giờ thấy hồ sơ tự duyệt dừng ở {@code AWAITING_REVIEW}.
 */
public enum ClaimSubmissionStatus {
    OCR_PENDING,
    ASSESSING,
    AWAITING_REVIEW,
    APPROVED,
    REJECTED,
    FAILED;

    /** Job còn việc với hồ sơ này ({@code next_attempt_at} có giá trị, nằm trong {@code ix_claim_submission_due}). */
    public boolean isDue() {
        return this == OCR_PENDING || this == ASSESSING;
    }

    /** Đã có báo cáo thẩm định. */
    public boolean isAssessed() {
        return this == AWAITING_REVIEW || this == APPROVED || this == REJECTED;
    }

    public boolean isDecided() {
        return this == APPROVED || this == REJECTED;
    }

    public boolean canTransitionTo(ClaimSubmissionStatus target) {
        return allowedTargets().contains(target);
    }

    private Set<ClaimSubmissionStatus> allowedTargets() {
        return switch (this) {
            case OCR_PENDING -> EnumSet.of(OCR_PENDING, ASSESSING, AWAITING_REVIEW, FAILED);
            case ASSESSING -> EnumSet.of(ASSESSING, AWAITING_REVIEW, FAILED);
            case AWAITING_REVIEW -> EnumSet.of(APPROVED, REJECTED);
            case APPROVED, REJECTED, FAILED -> EnumSet.noneOf(ClaimSubmissionStatus.class);
        };
    }
}
