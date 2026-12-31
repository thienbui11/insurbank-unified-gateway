package com.insurbank.policy.adapter.in.web;

import com.insurbank.policy.adapter.in.web.ClaimDecisionResponse.Amount;
import com.insurbank.policy.adapter.in.web.ClaimSubmissionResponse.InvoiceView;
import com.insurbank.policy.domain.model.Assessment;
import com.insurbank.policy.domain.model.ClaimSubmissionStatus;
import com.insurbank.policy.domain.model.ReviewQueue;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * Hàng chờ duyệt cho trang web: vừa đủ để người duyệt chọn hồ sơ. Trường trùng tên với {@link ClaimSubmissionResponse}
 * thì cùng nghĩa, nên trang dùng chung một luật cho danh sách và trang hồ sơ.
 *
 * <p>Không có báo cáo AI (chép câu chữ trên hóa đơn và thư gửi khách), mã hợp đồng, dấu vân tay hóa đơn: danh sách mở
 * nhiều hồ sơ một lúc nên chỉ mang những gì nó hiện ra. {@code assessment} là {@code null} khi báo cáo đã lưu không đọc
 * được.
 */
record ReviewQueueResponse(int total, int decidable, List<Item> items) {

    record Item(
            String claimId,
            String status,
            String benefit,
            LocalDate eventDate,
            String submittedBy,
            Instant createdAt,
            String behaviorStatus,
            InvoiceView invoice,
            AssessmentSummary assessment) {

        static Item of(ReviewQueue.Waiting w) {
            return new Item(
                    w.claimId(),
                    ClaimSubmissionStatus.AWAITING_REVIEW.name(),
                    w.benefit().name(),
                    w.eventDate(),
                    w.submittedBy(),
                    w.createdAt(),
                    w.behaviorStatus() == null ? null : w.behaviorStatus().name(),
                    w.invoiceCheck() == null
                            ? null
                            : new InvoiceView(w.invoiceCheck().name(), w.duplicateOfClaimId()),
                    AssessmentSummary.of(w.assessment()));
        }
    }

    record AssessmentSummary(
            String decision,
            Amount claimedAmount,
            Amount coveredAmount,
            Amount approvedAmount,
            Integer fraudScore,
            List<String> citedClauses,
            List<String> signals) {

        static AssessmentSummary of(Assessment a) {
            return a == null ? null : new AssessmentSummary(a.decision().name(), Amount.of(a.claimed()),
                    Amount.of(a.covered()), Amount.of(a.approved()), a.fraudScore(), a.citedClauses(), a.signals());
        }
    }

    static ReviewQueueResponse of(ReviewQueue queue) {
        return new ReviewQueueResponse(
                queue.total(), queue.decidable(), queue.items().stream().map(Item::of).toList());
    }
}
