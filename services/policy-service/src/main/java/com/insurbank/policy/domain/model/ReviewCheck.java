package com.insurbank.policy.domain.model;

import java.util.Objects;

/** Kết quả kiểm tra một yêu cầu duyệt chi của người duyệt. */
public sealed interface ReviewCheck {

    /** @param decision quyết định ghi vào {@code claim.decision} trước khi Java cắt theo hạn mức */
    record Approvable(Money amount, ClaimDecision decision) implements ReviewCheck {
        public Approvable {
            Objects.requireNonNull(amount, "amount");
            Objects.requireNonNull(decision, "decision");
        }
    }

    record Refused(ReviewRefusal refusal) implements ReviewCheck {
        public Refused {
            Objects.requireNonNull(refusal, "refusal");
        }
    }
}
