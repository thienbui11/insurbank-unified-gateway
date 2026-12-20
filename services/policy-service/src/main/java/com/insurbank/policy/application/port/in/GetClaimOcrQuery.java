package com.insurbank.policy.application.port.in;

import java.time.Duration;

/** Kết quả OCR của hồ sơ, đọc từ AI theo yêu cầu (Policy không lưu JSON OCR vì có tên, địa chỉ người mua). */
public interface GetClaimOcrQuery {

    Result ocr(String claimId);

    sealed interface Result {

        record Found(String json) implements Result {}

        record ClaimNotFound() implements Result {}

        /** AI đã dọn nội dung job (quá hạn lưu) hoặc không còn job. */
        record Purged() implements Result {}

        record Unavailable(Duration retryAfter) implements Result {}
    }
}
