package com.insurbank.payment.domain.model;

import java.util.EnumSet;
import java.util.Set;

/**
 * Trạng thái lệnh chi bồi thường, khớp {@code CHECK} trong V8__disbursement.sql. Cùng máy trạng thái với
 * {@link PaymentStatus} (ADR-0007) nhưng là enum riêng: "còn hiệu lực" ở đây là khác {@code FAILED}, tính theo claim
 * (V11, ADR-0023), còn payment tính theo kỳ phí.
 *
 * <ul>
 *   <li>{@code PENDING}: đã ghi ý định, chắc chắn CHƯA gọi ngân hàng.</li>
 *   <li>{@code PROCESSING}: có thể đã gọi ngân hàng.</li>
 *   <li>{@code UNKNOWN}: gọi ngân hàng không có câu trả lời chắc chắn. Không tự gửi lại, chờ đối soát.</li>
 *   <li>{@code SUCCEEDED}, {@code FAILED}: trạng thái cuối. Chi lại một lệnh {@code FAILED} là tạo lệnh mới.</li>
 * </ul>
 */
public enum DisbursementStatus {
    PENDING,
    PROCESSING,
    SUCCEEDED,
    FAILED,
    UNKNOWN;

    public boolean isTerminal() {
        return this == SUCCEEDED || this == FAILED;
    }

    /** Có thể đã gọi ngân hàng nhưng chưa có kết quả chắc chắn: đối soát phải hỏi lại ngân hàng (PR 9c). */
    public boolean awaitsReconciliation() {
        return this == PROCESSING || this == UNKNOWN;
    }

    public boolean canTransitionTo(DisbursementStatus target) {
        return allowedTargets().contains(target);
    }

    private Set<DisbursementStatus> allowedTargets() {
        return switch (this) {
            case PENDING -> EnumSet.of(PROCESSING);
            case PROCESSING -> EnumSet.of(SUCCEEDED, FAILED, UNKNOWN);
            case UNKNOWN -> EnumSet.of(SUCCEEDED, FAILED);
            case SUCCEEDED, FAILED -> EnumSet.noneOf(DisbursementStatus.class);
        };
    }
}
