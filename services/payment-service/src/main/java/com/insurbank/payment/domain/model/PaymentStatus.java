package com.insurbank.payment.domain.model;

import java.util.EnumSet;
import java.util.Set;

/**
 * Trạng thái payment, khớp {@code CHECK} trong V1__payment.sql (ADR-0007).
 *
 * <ul>
 *   <li>{@code PENDING}: đã ghi ý định, chắc chắn CHƯA gọi ngân hàng, retry an toàn.</li>
 *   <li>{@code PROCESSING}: có thể đã gọi ngân hàng, phải đối soát trước khi làm gì tiếp.</li>
 *   <li>{@code UNKNOWN}: gọi ngân hàng không có câu trả lời chắc chắn (timeout). Không tự retry.</li>
 *   <li>{@code SUCCEEDED}, {@code FAILED}: trạng thái cuối.</li>
 * </ul>
 */
public enum PaymentStatus {
    PENDING,
    PROCESSING,
    SUCCEEDED,
    FAILED,
    UNKNOWN;

    /**
     * "Còn hiệu lực" theo partial unique index {@code uq_payment_active_per_installment}: mỗi kỳ phí chỉ có tối
     * đa một payment ở các trạng thái này. {@code UNKNOWN} vẫn tính là hiệu lực vì tiền có thể đã bị trừ.
     */
    public boolean isActive() {
        return this != FAILED;
    }

    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED;
    }

    /**
     * Có thể đã gọi ngân hàng nhưng chưa có kết quả chắc chắn: job đối soát phải hỏi lại ngân hàng (ADR-0012).
     * {@code PENDING} không thuộc nhóm này: chắc chắn chưa gọi ngân hàng, và trong luồng hiện tại không bao giờ được
     * commit một mình (TX1 chuyển luôn sang {@code PROCESSING}).
     */
    public boolean awaitsReconciliation() {
        return this == PROCESSING || this == UNKNOWN;
    }

    public boolean canTransitionTo(PaymentStatus target) {
        return allowedTargets().contains(target);
    }

    private Set<PaymentStatus> allowedTargets() {
        return switch (this) {
            case PENDING -> EnumSet.of(PROCESSING);
            case PROCESSING -> EnumSet.of(SUCCEEDED, FAILED, UNKNOWN);
            // Đối soát: hỏi lại ngân hàng bằng payment.id rồi chốt kết quả
            case UNKNOWN -> EnumSet.of(SUCCEEDED, FAILED);
            case SUCCEEDED, FAILED -> EnumSet.noneOf(PaymentStatus.class);
        };
    }
}
