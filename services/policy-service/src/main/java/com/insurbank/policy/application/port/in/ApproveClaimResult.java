package com.insurbank.policy.application.port.in;

import com.insurbank.policy.domain.model.Claim;
import java.util.Objects;

/** Kết quả duyệt claim. Controller ánh xạ từng nhánh sang mã HTTP. */
public sealed interface ApproveClaimResult {

    /**
     * Claim đã được quyết định ({@code APPROVED} hoặc {@code REJECTED} vì hết hạn mức).
     *
     * @param replayed {@code true} nếu là kết quả lưu từ lần gửi trước cùng {@code Idempotency-Key}
     */
    record Decided(Claim claim, boolean replayed) implements ApproveClaimResult {
        public Decided {
            Objects.requireNonNull(claim, "claim");
        }
    }

    /** {@code claimId} đã được quyết định bởi một request khác (khóa idempotency khác): không quyết định lần hai. */
    record AlreadyDecided(Claim claim) implements ApproveClaimResult {
        public AlreadyDecided {
            Objects.requireNonNull(claim, "claim");
        }
    }

    /** Cùng {@code Idempotency-Key} nhưng nội dung khác lần trước. */
    record KeyReused() implements ApproveClaimResult {}

    /** Không duyệt và không ghi gì: hợp đồng, quyền lợi hay quyền duyệt không cho phép. */
    record Refused(ClaimRefusal refusal, String detail) implements ApproveClaimResult {
        public Refused {
            Objects.requireNonNull(refusal, "refusal");
            Objects.requireNonNull(detail, "detail");
        }
    }
}
