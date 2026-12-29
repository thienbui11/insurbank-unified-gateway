package com.insurbank.policy.domain.model;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Hồ sơ bồi thường nộp qua web ({@code policy.claim_submission}, V6): vòng đời từ lúc nộp ảnh tới khi có quyết định.
 * Dòng {@code policy.claim} (V5) vẫn là quyết định tiền; hai bảng nối bằng {@code claimId}.
 *
 * <p>Bất biến kiểm trong constructor, khớp CHECK của V6: còn việc cho job ⇔ có {@code nextAttemptAt}; {@code FAILED}
 * ⇔ có mã lỗi; {@code REJECTED} ⇔ có lý do; đã thẩm định ⇔ có báo cáo và trạng thái dữ liệu ngân hàng; đã quyết định
 * ⇔ có {@code decidedAt}. Mọi chuyển trạng thái đi qua method của record, không set field từ service.
 *
 * @param requestKey idempotency của lần nộp ({@code POST /v1/claims})
 * @param invoice định danh hóa đơn OCR đọc được (ADR-0017); {@code null} khi chưa OCR xong và ở hồ sơ có từ trước V7
 * @param reviewKey idempotency của lần người duyệt quyết định; {@code null} khi chưa duyệt hoặc hệ thống tự quyết
 * @param version optimistic lock đọc từ DB; {@code null} khi chưa lưu
 */
public record ClaimSubmission(
        UUID id,
        String claimId,
        UUID policyId,
        Benefit benefit,
        LocalDate eventDate,
        InvoiceType invoiceType,
        IncidentFacts incident,
        RequestKey requestKey,
        String submittedBy,
        ClaimSubmissionStatus status,
        UUID ocrJobId,
        InvoiceIdentity invoice,
        Assessment assessment,
        BehaviorStatus behaviorStatus,
        String failureCode,
        SubmissionRejection rejection,
        int attempts,
        Instant nextAttemptAt,
        RequestKey reviewKey,
        String reviewedBy,
        Instant decidedAt,
        Long version,
        Instant createdAt,
        Instant updatedAt) {

    /** Mã lỗi khi AI/Payment không trả lời quá số lần cho phép. */
    public static final String AI_UNAVAILABLE = "AI_UNAVAILABLE";

    /** Người thực hiện các chuyển trạng thái do job ({@code changed_by} của lịch sử). */
    public static final String SYSTEM_ACTOR = "system:claim-submission";

    private static final int CLAIM_ID_HEX = 12;

    public ClaimSubmission {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(claimId, "claimId");
        Objects.requireNonNull(policyId, "policyId");
        Objects.requireNonNull(benefit, "benefit");
        Objects.requireNonNull(eventDate, "eventDate");
        Objects.requireNonNull(invoiceType, "invoiceType");
        Objects.requireNonNull(requestKey, "requestKey");
        Objects.requireNonNull(submittedBy, "submittedBy");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(ocrJobId, "ocrJobId");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
        require(status.isDue() == (nextAttemptAt != null), "nextAttemptAt chỉ có khi job còn việc");
        require((status == ClaimSubmissionStatus.FAILED) == (failureCode != null), "failureCode chỉ có ở FAILED");
        require((status == ClaimSubmissionStatus.REJECTED) == (rejection != null), "rejection chỉ có ở REJECTED");
        require(!status.isAssessed() || (assessment != null && behaviorStatus != null),
                "Hồ sơ đã thẩm định phải có báo cáo và trạng thái dữ liệu ngân hàng");
        require(status.isDecided() == (decidedAt != null), "decidedAt chỉ có khi đã quyết định");
        require(attempts >= 0, "attempts âm");
    }

    /** Hồ sơ mới: chờ OCR, job nhận ngay. */
    public static ClaimSubmission submit(
            UUID id,
            String claimId,
            UUID policyId,
            Benefit benefit,
            LocalDate eventDate,
            InvoiceType invoiceType,
            IncidentFacts incident,
            RequestKey requestKey,
            String submittedBy,
            UUID ocrJobId,
            Instant now) {
        return new ClaimSubmission(id, claimId, policyId, benefit, eventDate, invoiceType, incident, requestKey,
                submittedBy, ClaimSubmissionStatus.OCR_PENDING, ocrJobId, null, null, null, null, null, 0, now, null,
                null, null, null, now, now);
    }

    /**
     * Mã hồ sơ {@code CLM-<năm>-<12 hex cuối của UUIDv7>}. Lấy phần cuối (ngẫu nhiên) chứ không phần đầu (mốc thời
     * gian): 8 hex đầu của UUIDv7 giống nhau cho mọi hồ sơ trong cùng khoảng một phút. Unique ở V6 là lưới cuối.
     */
    public static String claimIdOf(UUID id, LocalDate createdOn) {
        String hex = id.toString().replace("-", "");
        return "CLM-" + createdOn.getYear() + "-" + hex.substring(hex.length() - CLAIM_ID_HEX).toUpperCase(Locale.ROOT);
    }

    /** OCR chưa xong: hẹn lại, không tính là một lần thất bại. */
    public ClaimSubmission waitForOcr(Instant next, Instant now) {
        requireState(ClaimSubmissionStatus.OCR_PENDING);
        return reschedule(ClaimSubmissionStatus.OCR_PENDING, attempts, next, now);
    }

    /** OCR đã xong nhưng AI báo chưa sẵn sàng thẩm định (409): hẹn lại, không tính là thất bại. */
    public ClaimSubmission retryAssessmentLater(Instant next, Instant now) {
        return reschedule(ClaimSubmissionStatus.ASSESSING, attempts, next, now);
    }

    /**
     * AI hoặc Payment không trả lời ở bước {@code stage}: tính một lần thử, hẹn theo {@code policy}; hết lượt thì
     * {@code FAILED} ({@link #AI_UNAVAILABLE}).
     *
     * @param stage {@code OCR_PENDING} nếu chưa đọc được kết quả OCR, {@code ASSESSING} nếu OCR đã xong
     */
    public ClaimSubmission afterTransientFailure(ClaimSubmissionStatus stage, SubmissionRetryPolicy policy, Instant now) {
        require(stage.isDue(), "stage phải là OCR_PENDING hoặc ASSESSING");
        int tried = attempts + 1;
        if (policy.exhausted(tried)) {
            return transition(ClaimSubmissionStatus.FAILED, tried, null, assessment, behaviorStatus, AI_UNAVAILABLE,
                    null, reviewKey, reviewedBy, null, now);
        }
        return reschedule(stage, tried, now.plus(policy.delayAfter(tried)), now);
    }

    /** Lỗi không thử lại được (OCR thất bại, AI trả 422, ...). */
    public ClaimSubmission fail(String code, Instant now) {
        Objects.requireNonNull(code, "code");
        return transition(ClaimSubmissionStatus.FAILED, attempts, null, assessment, behaviorStatus, code, null,
                reviewKey, reviewedBy, null, now);
    }

    /** Có báo cáo thẩm định: chờ quyết định (người duyệt, hoặc tự duyệt ngay trong cùng transaction). */
    public ClaimSubmission assessed(Assessment report, BehaviorStatus behavior, Instant now) {
        return transition(ClaimSubmissionStatus.AWAITING_REVIEW, attempts, null, Objects.requireNonNull(report),
                Objects.requireNonNull(behavior), null, null, null, null, null, now);
    }

    /** Bốn mắt (ADR-0022): người nộp không quyết định hồ sơ của chính mình, kể cả từ chối. */
    public boolean canBeDecidedBy(String reviewer) {
        return !submittedBy.equals(reviewer);
    }

    /** @param by {@code system:auto} khi tự duyệt, {@code sub} người duyệt khi duyệt tay */
    public ClaimSubmission approve(String by, RequestKey key, Instant now) {
        requireOtherPerson(by);
        return transition(ClaimSubmissionStatus.APPROVED, attempts, null, assessment, behaviorStatus, null, null, key,
                Objects.requireNonNull(by), now, now);
    }

    public ClaimSubmission reject(SubmissionRejection reason, String by, RequestKey key, Instant now) {
        requireOtherPerson(by);
        return transition(ClaimSubmissionStatus.REJECTED, attempts, null, assessment, behaviorStatus, null,
                Objects.requireNonNull(reason), key, Objects.requireNonNull(by), now, now);
    }

    /** Gắn định danh hóa đơn vừa đọc từ kết quả OCR. Không đổi trạng thái: được lưu cùng lần chuyển trạng thái kế tiếp. */
    public ClaimSubmission withInvoice(InvoiceIdentity identity) {
        return new ClaimSubmission(id, claimId, policyId, benefit, eventDate, invoiceType, incident, requestKey,
                submittedBy, status, ocrJobId, Objects.requireNonNull(identity, "invoice"), assessment, behaviorStatus,
                failureCode, rejection, attempts, nextAttemptAt, reviewKey, reviewedBy, decidedAt, version, createdAt,
                updatedAt);
    }

    public ClaimSubmission withVersion(long newVersion) {
        return new ClaimSubmission(id, claimId, policyId, benefit, eventDate, invoiceType, incident, requestKey,
                submittedBy, status, ocrJobId, invoice, assessment, behaviorStatus, failureCode, rejection, attempts,
                nextAttemptAt, reviewKey, reviewedBy, decidedAt, newVersion, createdAt, updatedAt);
    }

    private ClaimSubmission reschedule(ClaimSubmissionStatus stage, int newAttempts, Instant next, Instant now) {
        return transition(stage, newAttempts, Objects.requireNonNull(next), assessment, behaviorStatus, null, null,
                reviewKey, reviewedBy, null, now);
    }

    private ClaimSubmission transition(
            ClaimSubmissionStatus target,
            int newAttempts,
            Instant next,
            Assessment newAssessment,
            BehaviorStatus newBehavior,
            String newFailureCode,
            SubmissionRejection newRejection,
            RequestKey newReviewKey,
            String newReviewedBy,
            Instant newDecidedAt,
            Instant now) {
        if (!status.canTransitionTo(target)) {
            throw new IllegalStateException("Hồ sơ " + claimId + " không chuyển được " + status + " → " + target);
        }
        return new ClaimSubmission(id, claimId, policyId, benefit, eventDate, invoiceType, incident, requestKey,
                submittedBy, target, ocrJobId, invoice, newAssessment, newBehavior, newFailureCode, newRejection,
                newAttempts, next, newReviewKey, newReviewedBy, newDecidedAt, version, createdAt,
                Objects.requireNonNull(now));
    }

    private void requireOtherPerson(String by) {
        if (!canBeDecidedBy(by)) {
            throw new IllegalStateException("Hồ sơ " + claimId + " không được quyết định bởi chính người nộp");
        }
    }

    private void requireState(ClaimSubmissionStatus expected) {
        if (status != expected) {
            throw new IllegalStateException("Hồ sơ " + claimId + " đang " + status + ", cần " + expected);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalArgumentException(message);
        }
    }
}
