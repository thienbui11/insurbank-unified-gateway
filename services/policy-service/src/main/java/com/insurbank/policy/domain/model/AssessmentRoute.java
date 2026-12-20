package com.insurbank.policy.domain.model;

/** Hồ sơ đi đâu sau khi có báo cáo thẩm định. */
public enum AssessmentRoute {
    /** Kênh AUTO: Java duyệt chi ngay, cùng transaction với lưu báo cáo. */
    AUTO_APPROVE,
    /** AI đề xuất từ chối (loại trừ theo điều khoản, VD M4): không trừ hạn mức, không có dòng {@code claim}. */
    REJECT,
    /** Người duyệt quyết định. */
    REVIEW
}
