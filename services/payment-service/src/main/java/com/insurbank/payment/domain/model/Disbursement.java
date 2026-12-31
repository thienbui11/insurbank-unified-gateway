package com.insurbank.payment.domain.model;

import com.insurbank.payment.domain.exception.DisbursementNotRetryableException;
import com.insurbank.payment.domain.exception.InvalidDisbursementTransitionException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Aggregate root: lệnh chi tiền bồi thường cho một claim vào tài khoản khách (PR 9b).
 *
 * <p>Bất biến (immutable) như {@link Payment}: mỗi chuyển trạng thái trả về bản mới, chỉ đi qua các method nghiệp vụ
 * theo {@link DisbursementStatus#canTransitionTo}. Constructor kiểm tra các ràng buộc giống {@code CHECK} ở DB
 * (thành công phải có {@code bankReference}, thất bại phải có {@code failureCode}, trạng thái cuối phải có
 * {@code completedAt}), nên adapter không dựng được một lệnh chi sai.
 *
 * <p>{@code id} (UUIDv7) đồng thời là {@code external_ref} gửi ngân hàng: ngân hàng idempotent theo nó, là lớp thứ ba
 * chống chi trùng sau inbox và hai unique index ở DB.
 *
 * <p>Mỗi claim có tối đa một lệnh chi <b>chưa thất bại</b> (V11, ADR-0023). Lệnh {@code FAILED} được chi lại bằng một
 * lệnh mới ({@link #retry}), không mở lại lệnh cũ: ngân hàng nhận diện lệnh theo {@code id}, gửi lại mã cũ chỉ nhận lại
 * lời từ chối cũ.
 *
 * @param sourceEventId {@code ClaimApproved.eventId} đã tạo ra lệnh chi đầu tiên, để truy vết
 * @param retryOf lệnh {@code FAILED} mà lệnh này chi lại, {@code null} nếu là lần chi đầu
 * @param requestedBy {@code sub} của người bấm chi lại, {@code null} nếu là lần chi đầu (tự động)
 * @param version giá trị optimistic lock đọc từ DB, {@code null} khi chưa lưu
 */
public record Disbursement(
        UUID id,
        ClaimPayout payout,
        UUID sourceEventId,
        UUID retryOf,
        String requestedBy,
        DisbursementStatus status,
        String bankReference,
        String failureCode,
        String failureMessage,
        Long version,
        Instant createdAt,
        Instant updatedAt,
        Instant completedAt) {

    /**
     * Lệnh ghi có chỉ có hiệu lực trong khoảng này kể từ khi tạo; ngân hàng từ chối lệnh đến muộn hơn. Cùng lý do với
     * {@link Payment#DEBIT_INSTRUCTION_VALIDITY}: sau hạn, "ngân hàng không có lệnh" mới đủ để đối soát chốt
     * {@code FAILED} (PR 9c).
     */
    public static final Duration CREDIT_INSTRUCTION_VALIDITY = Duration.ofMinutes(2);

    public static final int MAX_FAILURE_MESSAGE_LENGTH = 500;

    /** {@code payment.disbursement.requested_by VARCHAR(64)}. */
    public static final int MAX_REQUESTED_BY_LENGTH = 64;

    private static final String IDEMPOTENCY_PREFIX = "claim:";
    private static final String RETRY_PREFIX = "retry:";

    public Disbursement {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(payout, "payout");
        Objects.requireNonNull(sourceEventId, "sourceEventId");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(updatedAt, "updatedAt");
        if ((retryOf == null) != (requestedBy == null)) {
            throw new IllegalStateException("requestedBy chỉ có ở lệnh chi lại (ck_disbursement_requested_by)");
        }
        if ((status == DisbursementStatus.SUCCEEDED) != (bankReference != null)) {
            throw new IllegalStateException("bankReference chỉ có ở SUCCEEDED (ck_disbursement_succeeded_ref)");
        }
        if ((status == DisbursementStatus.FAILED) != (failureCode != null)) {
            throw new IllegalStateException("failureCode chỉ có ở FAILED (ck_disbursement_failed_code)");
        }
        if (status.isTerminal() != (completedAt != null)) {
            throw new IllegalStateException("completedAt chỉ có ở trạng thái cuối (ck_disbursement_terminal)");
        }
    }

    /** Khóa của lần chi đầu (ADR-0006): mỗi claim chỉ có một, dù sự kiện được giao bao nhiêu lần. */
    public static String idempotencyKeyOf(String claimId) {
        return IDEMPOTENCY_PREFIX + claimId;
    }

    /** Khóa của lệnh chi lại (ADR-0023): một lệnh thất bại chỉ sinh một lệnh chi lại, dù bao nhiêu người cùng bấm. */
    public static String retryKeyOf(UUID failedId) {
        return RETRY_PREFIX + failedId;
    }

    /** Lệnh chi mới ở {@code PENDING}: ghi ý định trước khi chạm vào tiền. */
    public static Disbursement initiate(UUID id, ClaimPayout payout, UUID sourceEventId, Instant now) {
        return new Disbursement(
                id, payout, sourceEventId, null, null, DisbursementStatus.PENDING, null, null, null, null, now, now, null);
    }

    /**
     * Lệnh mới ở {@code PENDING} chi lại lệnh {@code FAILED} này: cùng hồ sơ, tài khoản và số tiền, nên người bấm không
     * đổi được tiền đi đâu hay bao nhiêu. Hạn hiệu lực tính lại từ {@code now}.
     *
     * @throws DisbursementNotRetryableException lệnh chưa {@code FAILED}: tiền đã đi, hoặc có thể đã đi
     */
    public Disbursement retry(UUID newId, String requestedBy, Instant now) {
        if (status != DisbursementStatus.FAILED) {
            throw new DisbursementNotRetryableException(id, status);
        }
        requireText(requestedBy, "requestedBy");
        if (requestedBy.length() > MAX_REQUESTED_BY_LENGTH) {
            throw new IllegalArgumentException("requestedBy dài hơn " + MAX_REQUESTED_BY_LENGTH + " ký tự");
        }
        return new Disbursement(
                newId, payout, sourceEventId, id, requestedBy, DisbursementStatus.PENDING, null, null, null, null, now,
                now, null);
    }

    // ------------------------------------------------------------------ chuyển trạng thái

    /** {@code PENDING → PROCESSING}: ngay trước khi gọi ngân hàng, cùng TX1 với INSERT. */
    public Disbursement markProcessing(Instant now) {
        return transition(DisbursementStatus.PROCESSING, null, null, failureMessage, null, now);
    }

    /** Ngân hàng xác nhận đã ghi có. */
    public Disbursement markSucceeded(String bankRef, Instant now) {
        requireText(bankRef, "bankReference");
        return transition(DisbursementStatus.SUCCEEDED, bankRef, null, null, now, now);
    }

    /** Ngân hàng từ chối (VD {@code ACCOUNT_BLOCKED}): chắc chắn chưa ghi có. */
    public Disbursement markFailed(String code, String message, Instant now) {
        requireText(code, "failureCode");
        return transition(DisbursementStatus.FAILED, null, code, truncate(message), now, now);
    }

    /** Không biết ngân hàng đã ghi có hay chưa: KHÔNG tự gửi lại, chờ đối soát (ADR-0007). */
    public Disbursement markUnknown(String reason, Instant now) {
        return transition(DisbursementStatus.UNKNOWN, null, null, truncate(reason), null, now);
    }

    private Disbursement transition(
            DisbursementStatus target,
            String newBankReference,
            String newFailureCode,
            String newFailureMessage,
            Instant newCompletedAt,
            Instant now) {
        if (!status.canTransitionTo(target)) {
            throw new InvalidDisbursementTransitionException(id, status, target);
        }
        return new Disbursement(
                id,
                payout,
                sourceEventId,
                retryOf,
                requestedBy,
                target,
                newBankReference,
                newFailureCode,
                newFailureMessage,
                version,
                createdAt,
                Objects.requireNonNull(now, "now"),
                newCompletedAt);
    }

    // ------------------------------------------------------------------ truy cập

    public String idempotencyKey() {
        return retryOf == null ? idempotencyKeyOf(payout.claimId()) : retryKeyOf(retryOf);
    }

    public String claimId() {
        return payout.claimId();
    }

    public UUID policyId() {
        return payout.policyId();
    }

    public String payoutAccountRef() {
        return payout.payoutAccountRef();
    }

    public Money amount() {
        return payout.amount();
    }

    /** Tính từ {@code createdAt} đã lưu: use case và job đối soát luôn ra cùng một giá trị, không cần thêm cột. */
    public Instant creditInstructionExpiresAt() {
        return createdAt.plus(CREDIT_INSTRUCTION_VALIDITY);
    }

    /** Bản sao có version mới sau khi adapter lưu thành công. */
    public Disbursement withVersion(long newVersion) {
        return new Disbursement(
                id,
                payout,
                sourceEventId,
                retryOf,
                requestedBy,
                status,
                bankReference,
                failureCode,
                failureMessage,
                newVersion,
                createdAt,
                updatedAt,
                completedAt);
    }

    /** Không in token tài khoản, cũng không in người bấm chi lại ra log (G7). */
    @Override
    public String toString() {
        return "Disbursement[id=" + id + ", claimId=" + payout.claimId() + ", retryOf=" + retryOf + ", status="
                + status + ", amount=" + payout.amount() + ", version=" + version + "]";
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " không được rỗng");
        }
    }

    private static String truncate(String value) {
        return value == null || value.length() <= MAX_FAILURE_MESSAGE_LENGTH
                ? value
                : value.substring(0, MAX_FAILURE_MESSAGE_LENGTH);
    }
}
