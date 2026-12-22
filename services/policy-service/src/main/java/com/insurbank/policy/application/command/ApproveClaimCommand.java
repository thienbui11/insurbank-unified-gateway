package com.insurbank.policy.application.command;

import com.insurbank.policy.domain.model.ApprovalChannel;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.ClaimDecision;
import com.insurbank.policy.domain.model.InvoiceFingerprint;
import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.RequestKey;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Yêu cầu duyệt chi một claim: đề xuất của AI cộng dữ kiện claim, kèm kênh duyệt và người duyệt lấy từ JWT.
 *
 * <p>Tự kiểm tra trong constructor những gì không cần đọc DB: đề xuất chỉ là {@code APPROVE}/{@code PARTIAL},
 * {@code 0 < đề xuất <= yêu cầu}, cùng đơn vị tiền, Fraud Score 0-100, có điều khoản làm căn cứ, kênh {@code AUTO}
 * phải kèm định danh hóa đơn.
 *
 * @param proposed {@code approvedAmount} trong báo cáo thẩm định của AI
 * @param invoice dấu vân tay hóa đơn để chặn chi trùng (ADR-0017); {@code null} khi hồ sơ không có hóa đơn điện tử, khi
 *     đó chỉ người duyệt quyết định được
 * @param approverSubject {@code sub} của JWT; với kênh {@code AUTO} chỉ để log, {@code approvedBy} là
 *     {@code system:auto}
 */
public record ApproveClaimCommand(
        String claimId,
        UUID policyId,
        Benefit benefit,
        LocalDate eventDate,
        Money claimed,
        Money proposed,
        ClaimDecision aiDecision,
        List<String> citedClauses,
        int fraudScore,
        UUID assessmentId,
        InvoiceFingerprint invoice,
        ApprovalChannel channel,
        String approverSubject,
        RequestKey requestKey) {

    public ApproveClaimCommand {
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(benefit, "benefit");
        Objects.requireNonNull(eventDate, "eventDate");
        Objects.requireNonNull(claimed, "claimed");
        Objects.requireNonNull(proposed, "proposed");
        Objects.requireNonNull(aiDecision, "aiDecision");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(approverSubject, "approverSubject");
        Objects.requireNonNull(requestKey, "requestKey");
        if (claimId.isBlank() || claimId.length() > 40) {
            throw new IllegalArgumentException("claimId phải có 1-40 ký tự");
        }
        if (aiDecision == ClaimDecision.REJECT) {
            throw new IllegalArgumentException("Chỉ duyệt chi đề xuất APPROVE hoặc PARTIAL");
        }
        if (!proposed.isPositive() || proposed.isGreaterThan(claimed)) {
            throw new IllegalArgumentException("Cần 0 < đề xuất <= yêu cầu");
        }
        if (fraudScore < 0 || fraudScore > 100) {
            throw new IllegalArgumentException("Fraud Score ngoài 0-100");
        }
        if (channel == ApprovalChannel.AUTO && invoice == null) {
            throw new IllegalArgumentException("Kênh tự động phải có định danh hóa đơn để kiểm trùng");
        }
        citedClauses = List.copyOf(Objects.requireNonNull(citedClauses, "citedClauses"));
        if (citedClauses.isEmpty()) {
            throw new IllegalArgumentException("Phải có điều khoản làm căn cứ");
        }
        if (approverSubject.isBlank() || approverSubject.length() > 64) {
            throw new IllegalArgumentException("approverSubject phải có 1-64 ký tự");
        }
    }
}
