package com.insurbank.policy.application.command;

import com.insurbank.policy.domain.model.Money;
import com.insurbank.policy.domain.model.RequestKey;
import java.util.Objects;

/**
 * Người duyệt quyết định một hồ sơ {@code AWAITING_REVIEW} ({@code POST /v1/claims/{claimId}/review}).
 *
 * @param amount số người duyệt chốt khi {@code APPROVE}; {@code null} = dùng số AI đề xuất
 * @param note ghi chú, tối đa 500 ký tự; không ghi số tài khoản, CCCD
 * @param reviewer {@code sub} của người duyệt
 */
public record ReviewClaimCommand(
        String claimId, Decision decision, Money amount, String note, String reviewer, RequestKey requestKey) {

    public enum Decision {
        APPROVE,
        REJECT
    }

    public static final int MAX_NOTE_LENGTH = 500;

    public ReviewClaimCommand {
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(decision, "decision");
        Objects.requireNonNull(requestKey, "requestKey");
        if (reviewer == null || reviewer.isBlank() || reviewer.length() > 64) {
            throw new IllegalArgumentException("reviewer phải có 1-64 ký tự");
        }
        if (note != null && note.length() > MAX_NOTE_LENGTH) {
            throw new IllegalArgumentException("note tối đa " + MAX_NOTE_LENGTH + " ký tự");
        }
        if (decision == Decision.REJECT && amount != null) {
            throw new IllegalArgumentException("Từ chối không kèm số tiền");
        }
    }
}
