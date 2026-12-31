package com.insurbank.policy.adapter.in.web;

import com.insurbank.policy.adapter.in.web.ClaimDecisionResponse.Amount;
import com.insurbank.policy.adapter.in.web.ClaimSubmissionResponse.InvoiceView;
import com.insurbank.policy.domain.model.Assessment;
import com.insurbank.policy.domain.model.ClaimSubmission;
import com.insurbank.policy.domain.model.ReviewQueue;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

/**
 * Hàng chờ duyệt cho trang web: vừa đủ để người duyệt chọn hồ sơ. Trường trùng tên với {@link ClaimSubmissionResponse}
 * thì cùng nghĩa, nên trang dùng chung một luật cho danh sách và trang hồ sơ.
 *
 * <p>Không có báo cáo AI (chép câu chữ trên hóa đơn và thư gửi khách), mã hợp đồng, dấu vân tay hóa đơn: danh sách mở
 * nhiều hồ sơ một lúc nên chỉ mang những gì nó hiện ra.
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

        static Item of(ReviewQueue.Waiting waiting) {
            ClaimSubmission s = waiting.submission();
            return new Item(
                    s.claimId(),
                    s.status().name(),
                    s.benefit().name(),
                    s.eventDate(),
                    s.submittedBy(),
                    s.createdAt(),
                    s.behaviorStatus() == null ? null : s.behaviorStatus().name(),
                    s.invoice() == null
                            ? null
                            : new InvoiceView(s.invoice().check().name(), waiting.duplicateOfClaimId()),
                    AssessmentSummary.of(s.assessment()));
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
