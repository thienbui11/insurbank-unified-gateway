package com.insurbank.payment.application.port.in;

import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * Ảnh chụp payment trả cho client (khớp schema {@code Payment} trong {@code contracts/openapi/payment.yaml}). Không có
 * token tài khoản hay {@code customerRef} (G7): client không cần, và response được lưu lại trong
 * {@code idempotency_key.response_body}.
 */
public record PaymentView(
        UUID id,
        UUID policyId,
        UUID premiumScheduleId,
        int installmentNo,
        PaymentStatus status,
        PaymentChannel channel,
        Money amount,
        String bankReference,
        String failureCode,
        Instant createdAt,
        Instant completedAt) {

    public static PaymentView of(Payment p) {
        return new PaymentView(
                p.id(),
                p.policyId(),
                p.premiumScheduleId(),
                p.charge().installmentNo(),
                p.status(),
                p.channel(),
                p.amount(),
                p.bankReference(),
                p.failureCode(),
                p.createdAt(),
                p.completedAt());
    }
}
