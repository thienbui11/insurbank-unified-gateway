package com.insurbank.policy.application.service;

import com.insurbank.policy.domain.model.SubmissionRetryPolicy;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;

/**
 * Cấu hình {@code insurbank.claim-submission.*}.
 *
 * @param lease thời gian một pod giữ hồ sơ; phải lớn hơn timeout thẩm định của AI (90 s) cộng thời gian hỏi Payment,
 *     nếu không pod khác sẽ nhận lại hồ sơ khi pod đầu vẫn đang chờ AI (vô hại nhờ idempotency, nhưng phí một lần gọi)
 * @param behaviorRetryDelays khoảng chờ giữa các lần hỏi lại Payment trong cùng một lượt; số lần hỏi tối đa = số phần
 *     tử + 1
 * @param businessZone múi giờ nghiệp vụ (ngày hôm nay, 00:00 ngày hiệu lực gửi AI)
 */
public record ClaimSubmissionSettings(
        Duration lease, SubmissionRetryPolicy retry, List<Duration> behaviorRetryDelays, ZoneId businessZone) {

    public ClaimSubmissionSettings {
        Objects.requireNonNull(lease, "lease");
        Objects.requireNonNull(retry, "retry");
        behaviorRetryDelays = List.copyOf(Objects.requireNonNull(behaviorRetryDelays, "behaviorRetryDelays"));
        Objects.requireNonNull(businessZone, "businessZone");
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException("lease phải dương");
        }
    }
}
