package com.insurbank.policy.application.port.out;

import com.insurbank.policy.domain.model.Assessment;
import com.insurbank.policy.domain.model.IncidentFacts;
import com.insurbank.policy.domain.model.Money;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/**
 * Thẩm định đồng bộ của AI Service ({@code POST /v1/claims/assess}). Gửi lại cùng {@code idempotencyKey} nhận lại báo
 * cáo đã lưu, không thẩm định lại: nhờ vậy job thử lại sau khi mất phản hồi mà không sinh hai báo cáo.
 *
 * <p>Không bao giờ gọi trong transaction DB (bất biến 4). Lỗi tạm thời: {@link ExternalServiceUnavailableException}.
 */
public interface ClaimAssessmentPort {

    AssessOutcome assess(AssessRequest request);

    /**
     * Một yêu cầu thẩm định; khớp {@code AssessClaimRequest} của {@code contracts/openapi/ai-service.yaml}.
     *
     * @param inpatientUsed hạn mức nội trú đã dùng trong năm hợp đồng; {@code null} cho hợp đồng xe
     * @param incident {@code null} nếu người nhập không khai
     * @param behavior {@code null} khi Payment không trả đặc trưng: AI coi là không có tín hiệu
     * @param duplicateOfClaimId claim đã được chi bằng chính hóa đơn này (ADR-0017); {@code null} nếu chưa có. AI dùng để
     *     tính tín hiệu {@code DUP_INVOICE} và giải thích cho người duyệt; việc chặn tiền không dựa vào nó
     */
    record AssessRequest(
            String idempotencyKey,
            String claimId,
            String productVersion,
            UUID ocrJobId,
            OffsetDateTime effectiveAt,
            Money inpatientUsed,
            IncidentFacts incident,
            BehaviorFeaturesPort.BehaviorFeatures behavior,
            String duplicateOfClaimId) {

        public AssessRequest {
            Objects.requireNonNull(idempotencyKey, "idempotencyKey");
            Objects.requireNonNull(claimId, "claimId");
            Objects.requireNonNull(productVersion, "productVersion");
            Objects.requireNonNull(ocrJobId, "ocrJobId");
            Objects.requireNonNull(effectiveAt, "effectiveAt");
        }
    }

    sealed interface AssessOutcome {

        record Assessed(Assessment assessment) implements AssessOutcome {}

        /** AI 409 {@code claim-ocr-job-not-ready}: hỏi lại sau, không tính là thất bại. */
        record NotReady(Duration retryAfter) implements AssessOutcome {}

        /** AI 4xx khác (VD 422 {@code claim-ocr-result-purged}): không thử lại. */
        record Rejected(String code) implements AssessOutcome {}
    }
}
