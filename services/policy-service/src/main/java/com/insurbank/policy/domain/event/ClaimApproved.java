package com.insurbank.policy.domain.event;

import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.ClaimDecision;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.Policy;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Một claim vừa được duyệt chi và hạn mức đã trừ trong cùng transaction (hợp đồng {@code ClaimApproved.avsc}).
 *
 * <p>{@code eventId} = {@code outbox_event.id}, Payment dùng làm khóa inbox; Payment ghép khóa idempotency
 * {@code claim:{claimId}} để mỗi claim chỉ được chi một lần. {@code approved} là con số Java đã chốt, không phải con
 * số AI đề xuất. Tài khoản nhận tiền là tài khoản khách đã ủy quyền trích phí ({@code policy.debit_account_ref}).
 */
public record ClaimApproved(
        UUID eventId,
        Instant occurredAt,
        String claimId,
        UUID policyId,
        String policyNumber,
        String customerRef,
        String payoutAccountRef,
        Money claimed,
        Money approved,
        ClaimDecision decision,
        List<String> citedClauses,
        int fraudScore,
        UUID assessmentId,
        String approvedBy,
        Instant approvedAt) {

    public static final String EVENT_TYPE = "ClaimApproved";

    public ClaimApproved {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(occurredAt, "occurredAt");
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(policyNumber, "policyNumber");
        Objects.requireNonNull(customerRef, "customerRef");
        Objects.requireNonNull(payoutAccountRef, "payoutAccountRef");
        Objects.requireNonNull(claimed, "claimed");
        Objects.requireNonNull(approved, "approved");
        Objects.requireNonNull(decision, "decision");
        Objects.requireNonNull(approvedBy, "approvedBy");
        Objects.requireNonNull(approvedAt, "approvedAt");
        citedClauses = List.copyOf(citedClauses);
        if (!approved.isPositive() || decision == ClaimDecision.REJECT) {
            throw new IllegalArgumentException("ClaimApproved chỉ cho claim được chi: " + decision + ", " + approved);
        }
    }

    /** Chỉ phát cho claim {@code APPROVED} của đúng hợp đồng đang khóa. */
    public static ClaimApproved of(UUID eventId, Claim claim, Policy policy) {
        if (!claim.isApproved()) {
            throw new IllegalArgumentException("Claim " + claim.claimId() + " không được duyệt chi: " + claim.status());
        }
        if (!claim.policyId().equals(policy.id())) {
            throw new IllegalArgumentException("Claim " + claim.claimId() + " không thuộc hợp đồng " + policy.id());
        }
        return new ClaimApproved(
                eventId,
                claim.decidedAt(),
                claim.claimId(),
                policy.id(),
                policy.policyNumber(),
                policy.customerRef(),
                policy.debitAccountRef(),
                claim.claimed(),
                claim.approved(),
                claim.decision(),
                claim.citedClauses(),
                claim.fraudScore(),
                claim.assessmentId(),
                claim.approvedBy(),
                claim.decidedAt());
    }

    public String eventType() {
        return EVENT_TYPE;
    }

    /** Không in {@code customerRef}, {@code payoutAccountRef}: log không chứa tham chiếu khách hàng, tài khoản. */
    @Override
    public String toString() {
        return "ClaimApproved[" + eventId + ", " + claimId + ", policy " + policyId + ", " + approved + ", "
                + decision + "]";
    }
}
