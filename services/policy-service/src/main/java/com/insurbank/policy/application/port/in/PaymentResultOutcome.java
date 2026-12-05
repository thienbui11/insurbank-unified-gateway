package com.insurbank.policy.application.port.in;

/** Kết quả xử lý một sự kiện thanh toán; consumer ghi log và metric theo giá trị này. */
public enum PaymentResultOutcome {
    /** Kỳ phí đã cập nhật, hợp đồng giữ nguyên trạng thái. */
    APPLIED(false),
    /** Kỳ nợ cuối cùng được trả: hợp đồng {@code GRACE → ACTIVE}. */
    POLICY_REACTIVATED(false),
    /** Kỳ thu thất bại: hợp đồng {@code ACTIVE → GRACE}. */
    POLICY_ENTERED_GRACE(false),
    /** Kỳ thu thất bại khi kỳ nợ cũ nhất đã quá ân hạn: hợp đồng {@code LAPSED}. */
    POLICY_LAPSED(false),
    /** Sự kiện đã xử lý trước đó (inbox), không làm gì. */
    DUPLICATE_EVENT(false),
    /** Kỳ đã {@code PAID} bởi chính payment này (VD inbox đã bị dọn), không làm gì. */
    ALREADY_APPLIED(false),
    /** Thất bại đến khi kỳ không còn chờ kết quả (đã PAID, chưa thu, đã hủy): bỏ qua. */
    IGNORED_STALE_FAILURE(false),
    /** Tiền đã thu nhưng hợp đồng không còn hiệu lực (LAPSED, CANCELLED, ...): kỳ ghi PAID, cần vận hành xem xét. */
    PAID_ON_INACTIVE_POLICY(true),
    /** Tiền bị trừ cho kỳ đã hủy: kỳ giữ CANCELLED, cần hoàn tiền. */
    PAID_ON_CANCELLED_INSTALLMENT(true),
    /** Kỳ đã được một payment KHÁC trả: khách bị trừ hai lần, cần hoàn tiền. */
    DOUBLE_PAYMENT_DETECTED(true);

    private final boolean needsAttention;

    PaymentResultOutcome(boolean needsAttention) {
        this.needsAttention = needsAttention;
    }

    /** Tiền đã di chuyển nhưng không khớp nghĩa vụ phí: phải có người xử lý (hoàn tiền, khôi phục hợp đồng). */
    public boolean needsAttention() {
        return needsAttention;
    }
}
