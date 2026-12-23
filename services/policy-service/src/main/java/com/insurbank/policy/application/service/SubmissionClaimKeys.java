package com.insurbank.policy.application.service;

import com.insurbank.policy.application.command.ApproveClaimCommand;
import com.insurbank.policy.domain.model.ApprovalChannel;
import com.insurbank.policy.domain.model.Assessment;
import com.insurbank.policy.domain.model.ClaimDecision;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.InvoiceIdentity;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.RequestKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Dựng lệnh duyệt chi cho dòng {@code policy.claim} sinh từ hồ sơ nộp qua web (tự duyệt và người duyệt). Mỗi hồ sơ tối
 * đa một dòng {@code claim} ({@code uq_claim_request_key}, V5), kể cả khi job chạy lại:
 *
 * <ul>
 *   <li>{@code client_id = policy:claim-submission}: không trùng client OAuth2 nào gọi API 9a;
 *   <li>{@code idempotency_key = submission:<id hồ sơ>};
 *   <li>{@code request_hash} = SHA-256 nội dung lệnh (số tiền, quyết định, điều khoản, điểm, báo cáo, kênh).
 * </ul>
 */
final class SubmissionClaimKeys {

    static final String CLIENT_ID = "policy:claim-submission";

    private SubmissionClaimKeys() {}

    /**
     * @param proposed số đề xuất: của AI khi tự duyệt, của người duyệt khi duyệt tay
     * @param approver {@code sub} người duyệt; kênh AUTO ghi {@code system:auto} bất kể giá trị này
     */
    static ApproveClaimCommand approveCommand(
            ClaimSubmission submission,
            Money proposed,
            ClaimDecision decision,
            ApprovalChannel channel,
            String approver) {
        Assessment a = submission.assessment();
        InvoiceIdentity invoice = submission.invoice();
        String canonical = String.join("\n",
                submission.claimId(),
                submission.policyId().toString(),
                submission.benefit().name(),
                submission.eventDate().toString(),
                a.claimed().amount().toPlainString(),
                proposed.amount().toPlainString(),
                proposed.currencyCode(),
                decision.name(),
                String.join(",", a.citedClauses()),
                String.valueOf(a.fraudScore()),
                a.assessmentId().toString(),
                channel.name());
        RequestKey key = new RequestKey(CLIENT_ID, "submission:" + submission.id(), sha256(canonical));
        return new ApproveClaimCommand(submission.claimId(), submission.policyId(), submission.benefit(),
                submission.eventDate(), a.claimed(), proposed, decision, a.citedClauses(), a.fraudScore(),
                a.assessmentId(), invoice == null ? null : invoice.fingerprint(), channel, approver, key);
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM thiếu SHA-256", e);
        }
    }
}
