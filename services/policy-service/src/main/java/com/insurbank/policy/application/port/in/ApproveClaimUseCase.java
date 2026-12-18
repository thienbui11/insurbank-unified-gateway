package com.insurbank.policy.application.port.in;

import com.insurbank.policy.application.command.ApproveClaimCommand;

/**
 * Duyệt chi một claim: Java chốt {@code approvedAmount = min(đề xuất AI, hạn mức còn lại)}, trừ hạn mức, lưu claim và
 * ghi outbox {@code ClaimApproved} trong một transaction có khóa theo {@code policyId} (bất biến 7, ca E2).
 */
public interface ApproveClaimUseCase {

    ApproveClaimResult approve(ApproveClaimCommand command);
}
