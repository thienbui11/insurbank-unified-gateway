package com.insurbank.policy.domain.model;

/** Trạng thái claim ở Policy ({@code claim.status}). Claim được quyết định một lần, không chuyển trạng thái sau đó. */
public enum ClaimStatus {
    APPROVED,
    REJECTED
}
