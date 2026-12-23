package com.insurbank.policy.domain.model;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Một claim đã được Java quyết định ({@code policy.claim}). Claim chỉ được quyết định một lần: không có chuyển trạng
 * thái, không có setter.
 *
 * <p>Bất biến lặp lại các CHECK của V5:
 * <ul>
 *   <li>{@code 0 <= approved <= proposed <= claimed}, cùng đơn vị tiền;
 *   <li>quyết định {@code APPROVE} nghĩa là duyệt đúng số đề xuất (bị cắt thì là {@code PARTIAL});
 *   <li>Fraud Score dưới ngưỡng SIU (60): hồ sơ SIU không bao giờ thành claim đã quyết định;
 *   <li>có ít nhất một điều khoản làm căn cứ.
 * </ul>
 *
 * @param id khóa chính UUIDv7
 * @param claimId mã hồ sơ nghiệp vụ, VD {@code CLM-2026-1302}; mỗi mã chỉ được quyết định một lần
 * @param proposed số AI đề xuất ({@code approvedAmount} trong báo cáo thẩm định)
 * @param limitCharge {@code null} khi quyền lợi không có hạn mức năm
 * @param assessmentId id báo cáo thẩm định bên AI Service, có thể {@code null}
 * @param invoice dấu vân tay hóa đơn đã chi (ADR-0017); {@code null} khi hồ sơ không có hóa đơn điện tử (chỉ người duyệt
 *     duyệt được) và ở claim có từ trước V7, kể cả claim tự duyệt, nên không kiểm theo kênh ở đây
 */
public record Claim(
        UUID id,
        String claimId,
        UUID policyId,
        Benefit benefit,
        LocalDate eventDate,
        RequestKey requestKey,
        Money claimed,
        Money proposed,
        ClaimAdjudication adjudication,
        LimitCharge limitCharge,
        List<String> citedClauses,
        int fraudScore,
        UUID assessmentId,
        InvoiceFingerprint invoice,
        String approvedBy,
        Instant decidedAt) {

    public Claim {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(benefit, "benefit");
        Objects.requireNonNull(eventDate, "eventDate");
        Objects.requireNonNull(requestKey, "requestKey");
        Objects.requireNonNull(claimed, "claimed");
        Objects.requireNonNull(proposed, "proposed");
        Objects.requireNonNull(adjudication, "adjudication");
        Objects.requireNonNull(approvedBy, "approvedBy");
        Objects.requireNonNull(decidedAt, "decidedAt");
        if (claimId.isBlank() || claimId.length() > 40) {
            throw new IllegalArgumentException("claimId phải có 1-40 ký tự");
        }
        Money approved = adjudication.approved();
        if (!proposed.isPositive() || proposed.isGreaterThan(claimed) || approved.isGreaterThan(proposed)) {
            throw new IllegalArgumentException(
                    "Cần 0 <= duyệt <= đề xuất <= yêu cầu: " + approved + ", " + proposed + ", " + claimed);
        }
        if (adjudication.decision() == ClaimDecision.APPROVE && !approved.equals(proposed)) {
            throw new IllegalArgumentException("APPROVE phải duyệt đúng số đề xuất; bị cắt thì là PARTIAL");
        }
        if (fraudScore < 0 || ApprovalChannel.requiresSiu(fraudScore)) {
            throw new IllegalArgumentException("Fraud Score " + fraudScore + " không được quyết định chi");
        }
        citedClauses = List.copyOf(Objects.requireNonNull(citedClauses, "citedClauses"));
        if (citedClauses.isEmpty()) {
            throw new IllegalArgumentException("Claim phải có điều khoản làm căn cứ");
        }
        if (approvedBy.isBlank() || approvedBy.length() > 64) {
            throw new IllegalArgumentException("approvedBy phải có 1-64 ký tự");
        }
    }

    public boolean isApproved() {
        return adjudication.status() == ClaimStatus.APPROVED;
    }

    public ClaimStatus status() {
        return adjudication.status();
    }

    public ClaimDecision decision() {
        return adjudication.decision();
    }

    public Money approved() {
        return adjudication.approved();
    }

    /** Cùng khóa idempotency của cùng client thì là cùng một request (nội dung có thể khác). */
    public boolean sameRequestKey(RequestKey other) {
        return requestKey.clientId().equals(other.clientId())
                && requestKey.idempotencyKey().equals(other.idempotencyKey());
    }
}
