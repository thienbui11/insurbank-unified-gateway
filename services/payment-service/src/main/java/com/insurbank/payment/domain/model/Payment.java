package com.insurbank.payment.domain.model;

import com.insurbank.payment.domain.event.PaymentFailed;
import com.insurbank.payment.domain.event.PaymentSucceeded;
import com.insurbank.payment.domain.exception.InvalidPaymentTransitionException;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Aggregate root: một lần thu tiền cho một kỳ phí.
 *
 * <p>Bất biến (immutable): mỗi chuyển trạng thái trả về một instance mới, nên không có chuyện hai luồng cùng sửa
 * một object trong bộ nhớ. Chuyển trạng thái chỉ đi qua các method nghiệp vụ, kiểm tra theo
 * {@link PaymentStatus#canTransitionTo}; các ràng buộc giống {@code CHECK} trong DB được kiểm tra ở đây trước
 * (thành công phải có {@code bankReference}, trạng thái cuối phải có {@code completedAt}).
 *
 * <p>{@code version} là giá trị optimistic lock đọc từ DB ({@code null} khi chưa lưu), adapter dùng nó làm fencing
 * token khi cập nhật.
 */
public final class Payment {

    /**
     * Lệnh trích nợ chỉ có hiệu lực trong khoảng này kể từ khi tạo payment; ngân hàng từ chối lệnh đến muộn hơn
     * (ADR-0012). Nhờ vậy "ngân hàng không có lệnh" sau hạn này nghĩa là lệnh sẽ không bao giờ được thực hiện, và
     * job đối soát được phép chốt {@code FAILED} mà không sợ một lệnh đến trễ trừ tiền sau đó.
     */
    public static final Duration DEBIT_INSTRUCTION_VALIDITY = Duration.ofMinutes(2);

    private final UUID id;
    private final InstallmentCharge charge;
    private final PaymentChannel channel;
    private final PaymentStatus status;
    private final String bankReference;
    private final String failureCode;
    private final String failureMessage;
    private final String idempotencyKey;
    private final Long version;
    private final Instant createdAt;
    private final Instant updatedAt;
    private final Instant completedAt;

    private Payment(Builder b) {
        this.id = Objects.requireNonNull(b.id, "id");
        this.charge = Objects.requireNonNull(b.charge, "charge");
        this.channel = Objects.requireNonNull(b.channel, "channel");
        this.status = Objects.requireNonNull(b.status, "status");
        this.bankReference = b.bankReference;
        this.failureCode = b.failureCode;
        this.failureMessage = b.failureMessage;
        this.idempotencyKey = requireText(b.idempotencyKey, "idempotencyKey");
        this.version = b.version;
        this.createdAt = Objects.requireNonNull(b.createdAt, "createdAt");
        this.updatedAt = Objects.requireNonNull(b.updatedAt, "updatedAt");
        this.completedAt = b.completedAt;
        if (status == PaymentStatus.SUCCEEDED && (bankReference == null || bankReference.isBlank())) {
            throw new IllegalStateException("Payment SUCCEEDED phải có bankReference (ck_payment_succeeded_ref)");
        }
        if (status.isTerminal() != (completedAt != null)) {
            throw new IllegalStateException("completedAt chỉ có ở trạng thái cuối (ck_payment_terminal)");
        }
    }

    /** Tạo payment mới ở trạng thái {@code PENDING}: ghi ý định trước khi chạm vào tiền. */
    public static Payment initiate(
            UUID id, InstallmentCharge charge, PaymentChannel channel, String idempotencyKey, Instant now) {
        return new Builder()
                .id(id)
                .charge(charge)
                .channel(channel)
                .status(PaymentStatus.PENDING)
                .idempotencyKey(idempotencyKey)
                .createdAt(now)
                .updatedAt(now)
                .build();
    }

    /** Dựng lại từ dữ liệu đã lưu (chỉ adapter persistence dùng). */
    public static Builder restore() {
        return new Builder();
    }

    // ------------------------------------------------------------------ chuyển trạng thái

    /** {@code PENDING → PROCESSING}: ngay trước khi gọi ngân hàng. */
    public Payment markProcessing(Instant now) {
        return transition(PaymentStatus.PROCESSING, now).build();
    }

    /** Ngân hàng xác nhận đã trừ tiền. */
    public Payment markSucceeded(String bankRef, Instant now) {
        requireText(bankRef, "bankReference");
        return transition(PaymentStatus.SUCCEEDED, now).bankReference(bankRef).completedAt(now).build();
    }

    /** Ngân hàng từ chối (VD {@code INSUFFICIENT_FUNDS}): chắc chắn chưa trừ tiền. */
    public Payment markFailed(String code, String message, Instant now) {
        requireText(code, "failureCode");
        return transition(PaymentStatus.FAILED, now)
                .failureCode(code)
                .failureMessage(truncate(message, 500))
                .completedAt(now)
                .build();
    }

    /** Không biết ngân hàng đã trừ hay chưa: KHÔNG tự retry, chờ đối soát (ADR-0007). */
    public Payment markUnknown(String reason, Instant now) {
        return transition(PaymentStatus.UNKNOWN, now).failureMessage(truncate(reason, 500)).build();
    }

    private Builder transition(PaymentStatus target, Instant now) {
        if (!status.canTransitionTo(target)) {
            throw new InvalidPaymentTransitionException(id, status, target);
        }
        return toBuilder().status(target).updatedAt(Objects.requireNonNull(now, "now"));
    }

    // ------------------------------------------------------------------ sự kiện miền

    public PaymentSucceeded succeededEvent(UUID eventId, Instant occurredAt) {
        if (status != PaymentStatus.SUCCEEDED) {
            throw new IllegalStateException("Chỉ phát PaymentSucceeded khi payment SUCCEEDED, hiện tại: " + status);
        }
        return new PaymentSucceeded(eventId, occurredAt, id, charge, channel, bankReference, completedAt);
    }

    public PaymentFailed failedEvent(UUID eventId, Instant occurredAt, boolean retryable) {
        if (status != PaymentStatus.FAILED) {
            throw new IllegalStateException("Chỉ phát PaymentFailed khi payment FAILED, hiện tại: " + status);
        }
        return new PaymentFailed(
                eventId, occurredAt, id, charge, channel, failureCode, failureMessage, retryable, completedAt);
    }

    // ------------------------------------------------------------------ truy cập

    public UUID id() {
        return id;
    }

    public InstallmentCharge charge() {
        return charge;
    }

    public UUID policyId() {
        return charge.policyId();
    }

    public UUID premiumScheduleId() {
        return charge.premiumScheduleId();
    }

    public String debitAccountRef() {
        return charge.debitAccountRef();
    }

    public Money amount() {
        return charge.amount();
    }

    public PaymentChannel channel() {
        return channel;
    }

    public PaymentStatus status() {
        return status;
    }

    public String bankReference() {
        return bankReference;
    }

    public String failureCode() {
        return failureCode;
    }

    public String failureMessage() {
        return failureMessage;
    }

    public String idempotencyKey() {
        return idempotencyKey;
    }

    public Long version() {
        return version;
    }

    public Instant createdAt() {
        return createdAt;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    public Instant completedAt() {
        return completedAt;
    }

    /**
     * Hạn hiệu lực của lệnh trích nợ gửi ngân hàng. Tính từ {@code createdAt} (đã lưu DB) chứ không từ lúc gọi, nên
     * use case thu phí và job đối soát luôn ra cùng một giá trị mà không cần thêm cột.
     */
    public Instant debitInstructionExpiresAt() {
        return createdAt.plus(DEBIT_INSTRUCTION_VALIDITY);
    }

    /** Bản sao có version mới sau khi adapter lưu thành công. */
    public Payment withVersion(long newVersion) {
        return toBuilder().version(newVersion).build();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Payment other && id.equals(other.id) && Objects.equals(version, other.version);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, version);
    }

    /** Không in token tài khoản ra log (G7). */
    @Override
    public String toString() {
        return "Payment[id=" + id + ", status=" + status + ", premiumScheduleId=" + charge.premiumScheduleId()
                + ", amount=" + charge.amount() + ", version=" + version + "]";
    }

    private Builder toBuilder() {
        return new Builder()
                .id(id)
                .charge(charge)
                .channel(channel)
                .status(status)
                .bankReference(bankReference)
                .failureCode(failureCode)
                .failureMessage(failureMessage)
                .idempotencyKey(idempotencyKey)
                .version(version)
                .createdAt(createdAt)
                .updatedAt(updatedAt)
                .completedAt(completedAt);
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " không được rỗng");
        }
        return value;
    }

    private static String truncate(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    /** Builder để adapter dựng lại aggregate; mọi bất biến vẫn được kiểm tra trong constructor. */
    public static final class Builder {
        private UUID id;
        private InstallmentCharge charge;
        private PaymentChannel channel;
        private PaymentStatus status;
        private String bankReference;
        private String failureCode;
        private String failureMessage;
        private String idempotencyKey;
        private Long version;
        private Instant createdAt;
        private Instant updatedAt;
        private Instant completedAt;

        private Builder() {}

        public Builder id(UUID v) {
            this.id = v;
            return this;
        }

        public Builder charge(InstallmentCharge v) {
            this.charge = v;
            return this;
        }

        public Builder channel(PaymentChannel v) {
            this.channel = v;
            return this;
        }

        public Builder status(PaymentStatus v) {
            this.status = v;
            return this;
        }

        public Builder bankReference(String v) {
            this.bankReference = v;
            return this;
        }

        public Builder failureCode(String v) {
            this.failureCode = v;
            return this;
        }

        public Builder failureMessage(String v) {
            this.failureMessage = v;
            return this;
        }

        public Builder idempotencyKey(String v) {
            this.idempotencyKey = v;
            return this;
        }

        public Builder version(Long v) {
            this.version = v;
            return this;
        }

        public Builder createdAt(Instant v) {
            this.createdAt = v;
            return this;
        }

        public Builder updatedAt(Instant v) {
            this.updatedAt = v;
            return this;
        }

        public Builder completedAt(Instant v) {
            this.completedAt = v;
            return this;
        }

        public Payment build() {
            return new Payment(this);
        }
    }
}
