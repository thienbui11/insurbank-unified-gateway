package com.insurbank.policy.domain.model;

/** Vì sao người duyệt không duyệt chi được hồ sơ (luật ở {@link Assessment#checkReviewApproval}). */
public enum ReviewRefusal {
    /** Fraud Score từ 60: chuyển SIU, không ai duyệt chi (khớp {@code ck_claim_fraud_score} ở V5). */
    SIU_REFERRAL,
    /** AI tạm giữ không ghi số và người duyệt không nhập số. */
    AMOUNT_REQUIRED,
    AMOUNT_NOT_POSITIVE,
    /** Số người duyệt nhập vượt phần chi phí thuộc phạm vi bảo hiểm ({@code coveredAmount}). */
    AMOUNT_ABOVE_CAP,
    /** Báo cáo thiếu số tiền yêu cầu, trần, Fraud Score hoặc điều khoản trích dẫn: không có căn cứ để chi. */
    NOT_APPROVABLE
}
