package com.insurbank.policy.domain.model;

import java.util.Objects;
import java.util.Optional;

/**
 * Quyết định tiền của Java cho một claim: {@code approved = min(đề xuất AI, hạn mức còn lại)} (bất biến 7, ADR-0010).
 *
 * <ul>
 *   <li>Còn đủ hạn mức: duyệt đúng số đề xuất, giữ quyết định của AI ({@code APPROVE} hoặc {@code PARTIAL}).
 *   <li>Bị cắt: {@code PARTIAL}.
 *   <li>Hạn mức còn 0: {@code REJECTED}, lý do {@code LIMIT_EXHAUSTED}, số duyệt 0. Vẫn là một quyết định được ghi lại.
 * </ul>
 */
public record ClaimAdjudication(
        ClaimStatus status, ClaimDecision decision, Money approved, ClaimRejectionReason rejectionReason) {

    public ClaimAdjudication {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(decision, "decision");
        Objects.requireNonNull(approved, "approved");
        boolean isApproved = status == ClaimStatus.APPROVED;
        if (approved.isNegative() || isApproved != approved.isPositive()) {
            throw new IllegalArgumentException("APPROVED khi và chỉ khi số duyệt dương: " + status + ", " + approved);
        }
        if (isApproved == (decision == ClaimDecision.REJECT)) {
            throw new IllegalArgumentException(
                    "REJECTED khi và chỉ khi quyết định REJECT: " + status + ", " + decision);
        }
        if (isApproved != (rejectionReason == null)) {
            throw new IllegalArgumentException("Chỉ claim REJECTED mới có lý do từ chối: " + status);
        }
    }

    /**
     * @param aiDecision {@code APPROVE} hoặc {@code PARTIAL}
     * @param remaining hạn mức còn lại; rỗng nếu quyền lợi không có hạn mức năm
     */
    public static ClaimAdjudication decide(ClaimDecision aiDecision, Money proposed, Optional<Money> remaining) {
        Objects.requireNonNull(aiDecision, "aiDecision");
        Objects.requireNonNull(proposed, "proposed");
        Objects.requireNonNull(remaining, "remaining");
        if (aiDecision == ClaimDecision.REJECT) {
            throw new IllegalArgumentException("Đề xuất REJECT không đi qua đường duyệt chi");
        }
        if (!proposed.isPositive()) {
            throw new IllegalArgumentException("Số đề xuất phải dương: " + proposed);
        }
        Money approved = remaining.map(proposed::min).orElse(proposed);
        if (!approved.isPositive()) {
            return new ClaimAdjudication(ClaimStatus.REJECTED, ClaimDecision.REJECT,
                    Money.zero(proposed.currencyCode()), ClaimRejectionReason.LIMIT_EXHAUSTED);
        }
        ClaimDecision decision = proposed.isGreaterThan(approved) ? ClaimDecision.PARTIAL : aiDecision;
        return new ClaimAdjudication(ClaimStatus.APPROVED, decision, approved, null);
    }
}
