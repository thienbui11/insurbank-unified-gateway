package com.insurbank.policy.application.port.in;

import java.time.Duration;

/** Kết quả OCR của hồ sơ, đọc từ AI theo yêu cầu (Policy không lưu JSON OCR vì có tên, địa chỉ người mua). */
public interface GetClaimOcrQuery {

    Result ocr(String claimId);

    sealed interface Result {

        record Found(String json) implements Result {}

        record ClaimNotFound() implements Result {}

        /** AI đã dọn nội dung job (quá hạn lưu); dòng job vẫn còn, có {@code purgedAt}. */
        record Purged() implements Result {}

        /**
         * AI trả 404. Dọn theo hạn không xóa dòng job, nên đây không phải "đã dọn": Policy đang dùng tài khoản dịch
         * vụ khác lúc nộp (AI gắn job với {@code sub}) hoặc AI chạy trên DB khác.
         */
        record Missing() implements Result {}

        record Unavailable(Duration retryAfter) implements Result {}
    }
}
