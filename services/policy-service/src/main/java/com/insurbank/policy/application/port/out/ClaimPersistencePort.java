package com.insurbank.policy.application.port.out;

import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.RequestKey;
import java.util.Optional;

/**
 * Claim đã quyết định ({@code policy.claim}). Hai unique của V5 là lớp đúng đắn cuối cho idempotency:
 * {@code uq_claim_claim_id} (mỗi mã hồ sơ quyết định một lần) và {@code uq_claim_request_key} ({@code client_id},
 * {@code idempotency_key}).
 */
public interface ClaimPersistencePort {

    /** Tìm theo ({@code clientId}, {@code idempotencyKey}); bỏ qua {@code requestHash}. */
    Optional<Claim> findByRequestKey(RequestKey requestKey);

    Optional<Claim> findByClaimId(String claimId);

    /** INSERT trong transaction hiện tại; trùng unique thì hiện thực ném lỗi trùng khóa của Spring. */
    void insert(Claim claim);
}
