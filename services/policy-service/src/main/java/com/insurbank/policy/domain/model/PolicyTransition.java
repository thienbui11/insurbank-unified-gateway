package com.insurbank.policy.domain.model;

import java.util.Objects;

/**
 * Kết quả một lần chuyển trạng thái hợp đồng: hợp đồng sau khi đổi + dòng lịch sử phải ghi cùng transaction.
 *
 * <p>Gộp hai thứ vào một giá trị để adapter không thể lưu trạng thái mới mà quên ghi lịch sử.
 */
public record PolicyTransition(Policy policy, PolicyStatusChange change) {

    public PolicyTransition {
        Objects.requireNonNull(policy, "policy");
        Objects.requireNonNull(change, "change");
    }
}
