package com.insurbank.policy.domain.model;

/** Quyết định đề xuất trong báo cáo thẩm định của AI ({@code ClaimAssessment.decision}). Chỉ là đề xuất (ADR-0010). */
public enum AssessmentDecision {
    APPROVE,
    PARTIAL,
    REJECT,
    MANUAL_REVIEW,
    SIU_REFERRAL;

    /** Đề xuất có số tiền để duyệt chi (cùng tập giá trị với đường duyệt 9a). */
    public boolean proposesPayout() {
        return this == APPROVE || this == PARTIAL;
    }
}
