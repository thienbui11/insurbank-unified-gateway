package com.insurbank.policy.application.port.in;

/**
 * Lý do từ chối duyệt mà không ghi claim nào. Khác {@code REJECTED} vì hết hạn mức: đó là một quyết định được lưu và
 * trả lại khi gửi lại; ở đây không có gì thay đổi, client sửa dữ liệu hoặc chuyển kênh rồi gửi lại.
 */
public enum ClaimRefusal {
    POLICY_NOT_FOUND(404),
    POLICY_NOT_IN_FORCE(422),
    EVENT_OUTSIDE_COVERAGE(422),
    BENEFIT_NOT_COVERED(422),
    CURRENCY_MISMATCH(422),
    /** Hóa đơn đã được chi cho claim khác, có thể ở hợp đồng khác (ADR-0017). */
    DUPLICATE_INVOICE(422),
    /** Kênh tự động gặp hồ sơ Fraud Score 30-59: cần người duyệt. */
    MANUAL_APPROVAL_REQUIRED(403),
    /** Fraud Score từ 60: chuyển SIU, không ai được duyệt chi. */
    SIU_REFERRAL_REQUIRED(422);

    private final int responseStatus;

    ClaimRefusal(int responseStatus) {
        this.responseStatus = responseStatus;
    }

    public int responseStatus() {
        return responseStatus;
    }
}
