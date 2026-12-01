package com.insurbank.payment.domain.model;

import java.util.Objects;
import java.util.UUID;

/**
 * Khoản cần thu cho một kỳ phí: thu bao nhiêu, của hợp đồng nào, trích từ tài khoản nào.
 *
 * <p>{@code policyId} và {@code premiumScheduleId} là tham chiếu logic sang Policy Service (khác database, không
 * có FK). {@code customerRef} là CIF, {@code debitAccountRef} là token tài khoản: không có PII thô (G7).
 */
public record InstallmentCharge(
        UUID policyId,
        UUID premiumScheduleId,
        int installmentNo,
        String customerRef,
        String debitAccountRef,
        Money amount) {

    public InstallmentCharge {
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(premiumScheduleId, "premiumScheduleId");
        Objects.requireNonNull(amount, "amount");
        requireText(customerRef, "customerRef");
        requireText(debitAccountRef, "debitAccountRef");
        if (installmentNo <= 0) {
            throw new IllegalArgumentException("installmentNo phải > 0");
        }
        if (!amount.isPositive()) {
            throw new IllegalArgumentException("Số tiền thu phải > 0");
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " không được rỗng");
        }
    }

    /** Không in token tài khoản ra log. */
    @Override
    public String toString() {
        return "InstallmentCharge[policyId=" + policyId + ", premiumScheduleId=" + premiumScheduleId
                + ", installmentNo=" + installmentNo + ", amount=" + amount + "]";
    }
}
