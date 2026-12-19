package com.insurbank.policy.domain.model;

import java.time.LocalDate;
import java.util.Objects;

/**
 * Dấu vết claim đã đối chiếu với dòng {@code claim_limit} nào: năm hợp đồng (ngày bắt đầu) và hạn mức còn lại ngay sau
 * quyết định. Lưu cùng claim để trả lại y hệt khi client gửi lại cùng {@code Idempotency-Key}, và để kiểm toán trả lời
 * được "lúc duyệt còn bao nhiêu". Quyền lợi không có hạn mức năm thì claim không có {@code LimitCharge}.
 */
public record LimitCharge(LocalDate periodStart, Money remainingAfter) {

    public LimitCharge {
        Objects.requireNonNull(periodStart, "periodStart");
        Objects.requireNonNull(remainingAfter, "remainingAfter");
        if (remainingAfter.isNegative()) {
            throw new IllegalArgumentException("Hạn mức còn lại âm: " + remainingAfter);
        }
    }
}
