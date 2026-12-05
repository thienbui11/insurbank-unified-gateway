package com.insurbank.policy.domain.model;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Một dòng {@code policy_status_history}: ai đổi trạng thái hợp đồng, lúc nào, vì sao. Append-only, phục vụ kiểm toán.
 *
 * @param changedBy user id, hoặc {@code system:<thành phần>} khi hệ thống tự đổi
 */
public record PolicyStatusChange(
        UUID policyId, PolicyStatus from, PolicyStatus to, String reason, String changedBy, Instant changedAt) {

    public PolicyStatusChange {
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(changedBy, "changedBy");
        Objects.requireNonNull(changedAt, "changedAt");
        if (reason != null && reason.length() > 200) {
            reason = reason.substring(0, 200); // khớp VARCHAR(200)
        }
    }
}
