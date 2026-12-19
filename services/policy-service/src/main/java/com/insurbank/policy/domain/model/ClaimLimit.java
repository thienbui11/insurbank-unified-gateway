package com.insurbank.policy.domain.model;

import java.util.Objects;
import java.util.UUID;

/**
 * Hạn mức bồi thường của một quyền lợi trong một năm hợp đồng ({@code policy.claim_limit}).
 *
 * <p>Bất biến {@code 0 <= used <= limit} lặp lại {@code ck_claim_limit_used} của V5: code sai thì domain từ chối, lọt
 * qua domain thì DB từ chối. {@code version} là optimistic lock của dòng. Use case đã khóa dòng hợp đồng nên xung đột
 * không xảy ra trong luồng bình thường; version chỉ là lớp phòng thủ thêm.
 *
 * @param limit hạn mức chụp lúc mở năm: đổi cấu hình sản phẩm không đổi năm đang chạy
 * @param version {@code null} khi chưa lưu
 */
public record ClaimLimit(UUID policyId, Benefit benefit, PolicyPeriod period, Money limit, Money used, Long version) {

    public ClaimLimit {
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(benefit, "benefit");
        Objects.requireNonNull(period, "period");
        Objects.requireNonNull(limit, "limit");
        Objects.requireNonNull(used, "used");
        if (!limit.isPositive()) {
            throw new IllegalArgumentException("Hạn mức phải dương: " + limit);
        }
        if (!limit.sameCurrencyAs(used)) {
            throw new IllegalArgumentException("Hạn mức và số đã dùng khác đơn vị tiền: " + limit + ", " + used);
        }
        if (used.isNegative() || used.isGreaterThan(limit)) {
            throw new IllegalArgumentException("Số đã dùng " + used + " ngoài [0, " + limit + "]");
        }
    }

    /** Năm hợp đồng chưa có claim nào: chưa dùng gì, chưa lưu. */
    public static ClaimLimit open(UUID policyId, Benefit benefit, PolicyPeriod period, Money limit) {
        return new ClaimLimit(policyId, benefit, period, limit, Money.zero(limit.currencyCode()), null);
    }

    public Money remaining() {
        return limit.subtract(used);
    }

    /** Trừ hạn mức. Vượt phần còn lại là lỗi lập trình: số duyệt phải được cắt trước bằng {@link ClaimAdjudication}. */
    public ClaimLimit consume(Money amount) {
        if (!amount.isPositive()) {
            throw new IllegalArgumentException("Số trừ hạn mức phải dương: " + amount);
        }
        if (amount.isGreaterThan(remaining())) {
            throw new IllegalArgumentException("Trừ " + amount + " vượt hạn mức còn lại " + remaining());
        }
        return new ClaimLimit(policyId, benefit, period, limit, used.add(amount), version);
    }
}
