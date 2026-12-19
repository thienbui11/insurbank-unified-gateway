package com.insurbank.payment.domain.model;

import java.util.Objects;
import java.util.UUID;

/**
 * Khoản chi bồi thường mà Policy Service đã chốt (sự kiện {@code ClaimApproved}): chi cho claim nào, của hợp đồng
 * nào, vào tài khoản nào, bao nhiêu. Payment không tính lại số tiền: hạn mức đã được trừ bên Policy trong cùng
 * transaction với outbox (bất biến 7).
 *
 * @param payoutAccountRef token tài khoản nhận tiền, không phải số tài khoản thô; không bao giờ in ra log
 */
public record ClaimPayout(String claimId, UUID policyId, String payoutAccountRef, Money amount) {

    /** {@code payment.disbursement.claim_id VARCHAR(40)}, cùng độ dài với {@code policy.claim.claim_id}. */
    public static final int MAX_CLAIM_ID_LENGTH = 40;

    public static final int MAX_ACCOUNT_REF_LENGTH = 64;

    public ClaimPayout {
        requireText(claimId, "claimId", MAX_CLAIM_ID_LENGTH);
        Objects.requireNonNull(policyId, "policyId");
        requireText(payoutAccountRef, "payoutAccountRef", MAX_ACCOUNT_REF_LENGTH);
        Objects.requireNonNull(amount, "amount");
        if (!amount.isPositive()) {
            throw new IllegalArgumentException("Số tiền chi phải dương: " + amount);
        }
    }

    private static void requireText(String value, String name, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " không được rỗng");
        }
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(name + " dài quá " + maxLength + " ký tự");
        }
    }

    /** Không in token tài khoản ra log (G7). */
    @Override
    public String toString() {
        return "ClaimPayout[claimId=" + claimId + ", policyId=" + policyId + ", amount=" + amount + "]";
    }
}
