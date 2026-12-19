package com.insurbank.policy.domain.model;

/**
 * Trạng thái hợp đồng ({@code policy.status}, CHECK ở V1).
 *
 * <pre>
 * PENDING_ISSUE → ACTIVE ⇄ GRACE → LAPSED
 *                    └──────────→ CANCELLED / EXPIRED
 * </pre>
 *
 * <p>Tuần 4 chỉ hiện thực nhánh thu phí: {@code ACTIVE → GRACE} khi một kỳ thu thất bại, {@code GRACE → ACTIVE} khi
 * hết kỳ nợ, {@code GRACE → LAPSED} khi quá thời gian ân hạn (ADR-0014). Phát hành, hủy, hết hạn làm sau.
 */
public enum PolicyStatus {
    PENDING_ISSUE,
    ACTIVE,
    GRACE,
    LAPSED,
    CANCELLED,
    EXPIRED;

    /** Chỉ hợp đồng đang hiệu lực (kể cả đang ân hạn) mới được thu phí tự động. */
    public boolean collectsPremium() {
        return this == ACTIVE || this == GRACE;
    }

    /** Còn hiệu lực bảo hiểm, được bồi thường: thời gian ân hạn vẫn được bảo vệ (ADR-0014). */
    public boolean inForce() {
        return this == ACTIVE || this == GRACE;
    }
}
