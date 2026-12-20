package com.insurbank.policy.application.port.in;

import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimSubmission;
import java.util.Optional;

/** Tra cứu hồ sơ nộp qua web, kèm dòng quyết định tiền nếu đã có. Chỉ đọc. */
public interface GetClaimSubmissionQuery {

    Optional<View> findByClaimId(String claimId);

    /** @param claim {@code null} khi chưa có quyết định tiền */
    record View(ClaimSubmission submission, Claim claim) {}
}
