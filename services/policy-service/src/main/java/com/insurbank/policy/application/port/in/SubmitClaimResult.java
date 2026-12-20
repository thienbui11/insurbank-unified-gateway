package com.insurbank.policy.application.port.in;

import com.insurbank.policy.domain.model.ClaimSubmission;
import java.time.Duration;

public sealed interface SubmitClaimResult {

    /** @param replayed trả lại hồ sơ của lần gửi trước cùng {@code Idempotency-Key} */
    record Accepted(ClaimSubmission submission, boolean replayed) implements SubmitClaimResult {}

    /** Cùng khóa idempotency, khác nội dung. */
    record KeyReused() implements SubmitClaimResult {}

    record Refused(SubmitRefusal refusal) implements SubmitClaimResult {}

    /** AI từ chối ảnh. */
    record ImageRejected(int status, String code) implements SubmitClaimResult {}

    /** AI không trả lời; chưa ghi gì, client gửi lại cùng khóa. */
    record Unavailable(Duration retryAfter) implements SubmitClaimResult {}
}
