package com.insurbank.policy.domain.model;

/** Lý do hồ sơ kết thúc {@code REJECTED} ({@code claim_submission.rejection_reason}, CHECK ở V6). */
public enum SubmissionRejection {
    /** AI đề xuất từ chối theo điều khoản loại trừ; không có dòng {@code claim}. */
    AI_REJECTED,
    /** Java cắt hạn mức còn 0 lúc duyệt; có dòng {@code claim} {@code REJECTED}. */
    LIMIT_EXHAUSTED,
    /** Người duyệt từ chối. */
    REVIEWER_REJECTED
}
