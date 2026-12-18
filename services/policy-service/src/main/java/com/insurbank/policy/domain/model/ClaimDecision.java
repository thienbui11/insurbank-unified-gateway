package com.insurbank.policy.domain.model;

/**
 * Quyết định về số tiền ({@code claim.decision}). Đầu vào từ AI chỉ có thể là {@code APPROVE} hoặc {@code PARTIAL};
 * {@code REJECT} chỉ do Java đặt khi hết hạn mức.
 */
public enum ClaimDecision {
    APPROVE,
    PARTIAL,
    REJECT
}
