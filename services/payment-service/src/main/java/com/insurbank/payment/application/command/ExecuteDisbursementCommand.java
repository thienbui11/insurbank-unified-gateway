package com.insurbank.payment.application.command;

import com.insurbank.payment.domain.model.ClaimPayout;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.Money;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * Yêu cầu chi bồi thường, map từ sự kiện {@code ClaimApproved} (contracts/events).
 *
 * <p>{@code eventId} là {@code ClaimApproved.eventId}, dùng làm khóa inbox. Khóa chống chi trùng thật sự là
 * {@code claim:{claimId}}: một claim chỉ có một lần chi đầu dù sự kiện được giao bao nhiêu lần.
 */
public record ExecuteDisbursementCommand(UUID eventId, ClaimPayout payout) {

    /** Quyết định được chi tiền. {@code REJECT}, {@code MANUAL_REVIEW}, {@code SIU_REFERRAL} không có sự kiện. */
    private static final Set<String> PAYABLE_DECISIONS = Set.of("APPROVE", "PARTIAL");

    /** Ngưỡng SIU (ADR-0010), khớp {@code ck_claim_fraud_score} bên Policy. */
    private static final int SIU_THRESHOLD = 60;

    public ExecuteDisbursementCommand {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(payout, "payout");
    }

    /**
     * Dựng lệnh từ dữ liệu của {@code ClaimApproved}, kiểm tra lại các điều kiện chi mà Policy đã bảo đảm.
     *
     * <p>Phòng thủ nhiều lớp: Policy chặn bằng quyền và {@code CHECK}, nhưng Payment là nơi tiền rời ngân hàng nên
     * cũng từ chối sự kiện sai hợp đồng (quyết định không được chi, Fraud Score từ ngưỡng SIU). Lỗi ở đây là lỗi dữ
     * liệu của message, consumer chuyển thẳng sang DLT.
     *
     * @throws IllegalArgumentException sự kiện không đủ điều kiện chi
     */
    public static ExecuteDisbursementCommand ofApprovedClaim(
            UUID eventId,
            String claimId,
            UUID policyId,
            String payoutAccountRef,
            Money approvedAmount,
            String decision,
            int fraudScore) {
        if (!PAYABLE_DECISIONS.contains(decision)) {
            throw new IllegalArgumentException("Quyết định không được chi tiền: " + decision);
        }
        if (fraudScore < 0 || fraudScore >= SIU_THRESHOLD) {
            throw new IllegalArgumentException("Fraud Score " + fraudScore + " ngoài khoảng được chi [0, 60)");
        }
        return new ExecuteDisbursementCommand(
                eventId, new ClaimPayout(claimId, policyId, payoutAccountRef, approvedAmount));
    }

    public String idempotencyKey() {
        return Disbursement.idempotencyKeyOf(payout.claimId());
    }
}
