package com.insurbank.policy.domain.model;

import java.util.List;
import java.util.Objects;

/**
 * Hồ sơ đang chờ người duyệt, nhìn từ một người duyệt cụ thể. Hai con số và danh sách lấy ở cùng một thời điểm.
 *
 * @param total mọi hồ sơ đang chờ, kể cả hồ sơ do chính người này nộp
 * @param decidable số hồ sơ người này được quyết định: người nộp không tự duyệt (ADR-0022)
 * @param items phần đầu của hàng chờ, có thể ngắn hơn {@code total}
 */
public record ReviewQueue(int total, int decidable, List<Waiting> items) {

    public ReviewQueue {
        items = List.copyOf(items);
    }

    /** @param duplicateOfClaimId claim khác đã được chi bằng hóa đơn của hồ sơ này; {@code null} nếu không trùng */
    public record Waiting(ClaimSubmission submission, String duplicateOfClaimId) {
        public Waiting {
            Objects.requireNonNull(submission, "submission");
        }
    }
}
