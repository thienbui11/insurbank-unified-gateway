package com.insurbank.policy.domain.model;

/**
 * Kênh duyệt chi: ai được duyệt hồ sơ có Fraud Score bao nhiêu. Ngưỡng khớp {@code fraud_thresholds} của
 * {@code golden_cases.json} và báo cáo thẩm định bên AI: dưới 30 là hồ sơ sạch, 30-59 cần người xem, từ 60 chuyển SIU.
 *
 * <ul>
 *   <li>{@link #AUTO}: tài khoản dịch vụ (scope {@code claims:approve:auto}), chỉ hồ sơ dưới 30;
 *       {@code approvedBy = system:auto} như mô tả trong {@code ClaimApproved.avsc}.
 *   <li>{@link #MANUAL}: người duyệt hồ sơ do người khác nộp (scope {@code claims:approve}, ADR-0022), tới 59, ghi id người
 *       duyệt.
 * </ul>
 *
 * <p>Từ 60 không kênh nào duyệt được; CHECK {@code ck_claim_fraud_score} ở V5 chặn thêm một lớp.
 */
public enum ApprovalChannel {
    AUTO(30),
    MANUAL(60);

    public static final String AUTO_APPROVER = "system:auto";

    private final int fraudScoreBelow;

    ApprovalChannel(int fraudScoreBelow) {
        this.fraudScoreBelow = fraudScoreBelow;
    }

    public boolean permits(int fraudScore) {
        return validScore(fraudScore) < fraudScoreBelow;
    }

    /** Hồ sơ phải chuyển bộ phận điều tra gian lận (SIU): không kênh nào được duyệt chi. */
    public static boolean requiresSiu(int fraudScore) {
        return !MANUAL.permits(fraudScore);
    }

    public String approvedBy(String subject) {
        return this == AUTO ? AUTO_APPROVER : subject;
    }

    private static int validScore(int fraudScore) {
        if (fraudScore < 0 || fraudScore > 100) {
            throw new IllegalArgumentException("Fraud Score ngoài 0-100: " + fraudScore);
        }
        return fraudScore;
    }
}
