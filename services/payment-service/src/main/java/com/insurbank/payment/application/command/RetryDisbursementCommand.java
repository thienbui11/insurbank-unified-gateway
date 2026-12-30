package com.insurbank.payment.application.command;

import com.insurbank.payment.domain.model.Disbursement;
import java.util.Objects;
import java.util.UUID;

/**
 * Yêu cầu chi lại một lệnh chi đã thất bại (ADR-0023). Chỉ có lệnh nào và ai bấm: số tiền, tài khoản nhận chép từ lệnh
 * thất bại, nên client không có chỗ nào để gửi giá trị khác.
 *
 * @param failedDisbursementId lệnh thất bại, đồng thời là khóa chống bấm trùng
 * @param requestedBy {@code sub} của người bấm
 */
public record RetryDisbursementCommand(UUID failedDisbursementId, String requestedBy) {

    public RetryDisbursementCommand {
        Objects.requireNonNull(failedDisbursementId, "failedDisbursementId");
        if (requestedBy == null
                || requestedBy.isBlank()
                || requestedBy.length() > Disbursement.MAX_REQUESTED_BY_LENGTH) {
            throw new IllegalArgumentException("requestedBy phải có 1-" + Disbursement.MAX_REQUESTED_BY_LENGTH + " ký tự");
        }
    }
}
