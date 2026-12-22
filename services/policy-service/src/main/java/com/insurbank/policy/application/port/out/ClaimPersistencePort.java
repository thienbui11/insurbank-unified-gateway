package com.insurbank.policy.application.port.out;

import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.InvoiceFingerprint;
import com.insurbank.policy.domain.model.RequestKey;
import java.util.Optional;

/**
 * Claim đã quyết định ({@code policy.claim}). Hai unique của V5 là lớp đúng đắn cuối cho idempotency:
 * {@code uq_claim_claim_id} (mỗi mã hồ sơ quyết định một lần) và {@code uq_claim_request_key} ({@code client_id},
 * {@code idempotency_key}). Partial unique index {@code uq_claim_approved_per_invoice} của V7 là lớp đúng đắn cuối cho
 * "mỗi hóa đơn chi một lần" (ADR-0017).
 */
public interface ClaimPersistencePort {

    /** Tìm theo ({@code clientId}, {@code idempotencyKey}); bỏ qua {@code requestHash}. */
    Optional<Claim> findByRequestKey(RequestKey requestKey);

    Optional<Claim> findByClaimId(String claimId);

    /** Claim {@code APPROVED} đang giữ hóa đơn này, ở bất kỳ hợp đồng nào. Claim bị từ chối không giữ hóa đơn. */
    Optional<Claim> findApprovedByInvoice(InvoiceFingerprint invoice);

    /**
     * INSERT trong transaction hiện tại. Nếu transaction khác đang ghi claim cùng hóa đơn thì chờ nó kết thúc.
     *
     * @return {@code false} nếu hóa đơn đã có claim {@code APPROVED}: không ghi gì và transaction vẫn dùng tiếp được.
     *     Trùng mã claim hay khóa idempotency thì ném lỗi trùng khóa của Spring
     */
    boolean insert(Claim claim);
}
