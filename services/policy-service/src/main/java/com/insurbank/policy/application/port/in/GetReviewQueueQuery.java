package com.insurbank.policy.application.port.in;

import com.insurbank.policy.domain.model.ReviewQueue;

/** Hàng chờ duyệt. Chỉ đọc; quyền {@code claims:approve} kiểm ở {@code SecurityConfig}. */
public interface GetReviewQueueQuery {

    /** @param reviewer {@code sub} của người gọi: hồ sơ người này tự nộp xuống cuối và không tính vào số quyết định được */
    ReviewQueue awaitingReview(String reviewer);
}
