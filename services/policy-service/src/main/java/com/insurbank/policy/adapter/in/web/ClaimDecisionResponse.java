package com.insurbank.policy.adapter.in.web;

import com.insurbank.policy.domain.model.Claim;
import com.insurbank.policy.domain.model.Money;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Schema {@code ClaimDecision} trong OpenAPI. Tiền là chuỗi {@code "8000000.00"}, không phải số.
 *
 * @param remainingLimit hạn mức năm còn lại ngay sau quyết định; {@code null} khi quyền lợi không có hạn mức năm
 */
record ClaimDecisionResponse(
        String claimId,
        UUID policyId,
        String benefit,
        LocalDate eventDate,
        String status,
        String decision,
        String rejectionReason,
        Amount claimedAmount,
        Amount proposedAmount,
        Amount approvedAmount,
        Amount remainingLimit,
        List<String> citedClauses,
        int fraudScore,
        UUID assessmentId,
        String approvedBy,
        Instant decidedAt) {

    record Amount(String amount, String currency) {

        static Amount of(Money money) {
            return money == null ? null : new Amount(money.amount().toPlainString(), money.currencyCode());
        }
    }

    static ClaimDecisionResponse of(Claim c) {
        var reason = c.adjudication().rejectionReason();
        return new ClaimDecisionResponse(
                c.claimId(),
                c.policyId(),
                c.benefit().name(),
                c.eventDate(),
                c.status().name(),
                c.decision().name(),
                reason == null ? null : reason.name(),
                Amount.of(c.claimed()),
                Amount.of(c.proposed()),
                Amount.of(c.approved()),
                c.limitCharge() == null ? null : Amount.of(c.limitCharge().remainingAfter()),
                c.citedClauses(),
                c.fraudScore(),
                c.assessmentId(),
                c.approvedBy(),
                c.decidedAt());
    }
}
