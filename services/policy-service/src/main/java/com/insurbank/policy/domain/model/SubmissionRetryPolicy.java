package com.insurbank.policy.domain.model;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Hẹn lại khi AI hoặc Payment không trả lời: chờ theo {@code backoff} (lần thứ n dùng phần tử n, hết danh sách thì
 * dùng phần tử cuối), tới {@code maxAttempts} lần thì dừng. Mặc định 10 s → 30 s → 2 phút → 10 phút, tối đa 8 lần
 * (khoảng 50 phút): đủ cho AI khởi động lại, không đủ để hồ sơ treo cả ngày mà không ai biết.
 */
public record SubmissionRetryPolicy(List<Duration> backoff, int maxAttempts) {

    public SubmissionRetryPolicy {
        backoff = List.copyOf(Objects.requireNonNull(backoff, "backoff"));
        if (backoff.isEmpty() || backoff.stream().anyMatch(d -> d.isNegative() || d.isZero())) {
            throw new IllegalArgumentException("backoff phải có ít nhất một khoảng chờ dương");
        }
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts phải >= 1");
        }
    }

    /** @param attemptNo số thứ tự lần thử vừa thất bại, bắt đầu từ 1 */
    public Duration delayAfter(int attemptNo) {
        return backoff.get(Math.min(Math.max(attemptNo, 1), backoff.size()) - 1);
    }

    public boolean exhausted(int attempts) {
        return attempts >= maxAttempts;
    }
}
