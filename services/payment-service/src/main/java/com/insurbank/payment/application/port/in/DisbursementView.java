package com.insurbank.payment.application.port.in;

import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import java.time.Instant;
import java.util.UUID;

/**
 * Ảnh chụp lệnh chi trả cho client (schema {@code Disbursement} trong {@code contracts/openapi/payment.yaml}). Không có
 * token tài khoản nhận hay {@code customerRef} (G7), không có thông điệp lỗi chi tiết của ngân hàng, không có người bấm
 * chi lại.
 *
 * @param retryOf lệnh thất bại mà lệnh này chi lại, {@code null} nếu là lần chi đầu
 */
public record DisbursementView(
        UUID id,
        String claimId,
        UUID policyId,
        DisbursementStatus status,
        Money amount,
        String bankReference,
        String failureCode,
        UUID retryOf,
        Instant createdAt,
        Instant completedAt) {

    public static DisbursementView of(Disbursement d) {
        return new DisbursementView(
                d.id(),
                d.claimId(),
                d.policyId(),
                d.status(),
                d.amount(),
                d.bankReference(),
                d.failureCode(),
                d.retryOf(),
                d.createdAt(),
                d.completedAt());
    }
}
