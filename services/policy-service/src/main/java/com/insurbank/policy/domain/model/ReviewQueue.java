package com.insurbank.policy.domain.model;

import java.time.Instant;
import java.time.LocalDate;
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

    /**
     * Một dòng của hàng chờ. Không dùng {@link ClaimSubmission}: aggregate đó đòi hồ sơ chờ duyệt phải có báo cáo hợp
     * lệ, còn danh sách phải hiện được cả hồ sơ có báo cáo hỏng.
     *
     * @param invoiceCheck {@code null} khi hồ sơ được thẩm định từ trước V7
     * @param duplicateOfClaimId claim khác đã được chi bằng hóa đơn của hồ sơ này; {@code null} nếu không trùng
     * @param assessment {@code null} khi báo cáo đã lưu không đọc được
     */
    public record Waiting(
            String claimId,
            Benefit benefit,
            LocalDate eventDate,
            String submittedBy,
            Instant createdAt,
            BehaviorStatus behaviorStatus,
            InvoiceCheck invoiceCheck,
            String duplicateOfClaimId,
            Assessment assessment) {

        public Waiting {
            Objects.requireNonNull(claimId, "claimId");
            Objects.requireNonNull(benefit, "benefit");
            Objects.requireNonNull(eventDate, "eventDate");
            Objects.requireNonNull(submittedBy, "submittedBy");
            Objects.requireNonNull(createdAt, "createdAt");
        }
    }
}
