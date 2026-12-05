package com.insurbank.payment.adapter.in.web;

import com.insurbank.payment.application.port.in.PaymentView;
import java.time.Instant;
import java.util.UUID;

/** Schema {@code Payment} trong OpenAPI. Tiền là chuỗi {@code "1250000.00"}, không phải số. */
record PaymentResponse(
        UUID id,
        UUID policyId,
        UUID premiumScheduleId,
        int installmentNo,
        String status,
        String channel,
        Amount amount,
        String bankReference,
        String failureCode,
        Instant createdAt,
        Instant completedAt) {

    record Amount(String amount, String currency) {}

    static PaymentResponse of(PaymentView p) {
        return new PaymentResponse(
                p.id(),
                p.policyId(),
                p.premiumScheduleId(),
                p.installmentNo(),
                p.status().name(),
                p.channel().name(),
                new Amount(p.amount().amount().toPlainString(), p.amount().currencyCode()),
                p.bankReference(),
                p.failureCode(),
                p.createdAt(),
                p.completedAt());
    }
}
