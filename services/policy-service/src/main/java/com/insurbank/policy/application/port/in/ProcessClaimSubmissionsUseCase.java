package com.insurbank.policy.application.port.in;

import java.util.Optional;

/** Một lượt của {@code ClaimSubmissionJob}: nhận một hồ sơ đến hạn và đưa nó đi tiếp một bước. */
public interface ProcessClaimSubmissionsUseCase {

    /** @return rỗng nếu không có hồ sơ nào đến hạn */
    Optional<Outcome> processNext();

    enum Outcome {
        /** OCR chưa xong, hẹn lại. */
        WAITING_FOR_OCR,
        /** AI/Payment tạm thời không trả lời, hoặc AI chưa sẵn sàng: hẹn lại. */
        RETRY_SCHEDULED,
        AUTO_APPROVED,
        /** Tự duyệt nhưng hạn mức đã hết: claim {@code REJECTED} ({@code LIMIT_EXHAUSTED}). */
        LIMIT_EXHAUSTED,
        AI_REJECTED,
        AWAITING_REVIEW,
        /** Ảnh không đọc được: hồ sơ {@code FAILED}, người nộp phải nộp ảnh khác. Không phải sự cố. */
        FAILED_UNREADABLE,
        /**
         * Hệ thống không đọc hay không thẩm định được: hồ sơ {@code FAILED} dù người nộp không làm gì sai. Làm bật cảnh báo
         * {@code ClaimSubmissionFailed}, nên không gộp với {@link #FAILED_UNREADABLE}.
         */
        FAILED_SYSTEM,
        /** Pod khác đã nhận lại hồ sơ (hết hạn giữ): bỏ kết quả lượt này. */
        LEASE_LOST
    }
}
