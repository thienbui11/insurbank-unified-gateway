package com.insurbank.policy.domain.model;

import com.insurbank.policy.domain.exception.InvalidScheduleTransitionException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

/**
 * Một kỳ phí của hợp đồng (một dòng {@code premium_schedule}). {@code id} chính là {@code premiumScheduleId} mà
 * Payment dùng để chống thu trùng một kỳ.
 *
 * <p>Máy trạng thái: xem {@link ScheduleStatus}. Mỗi lần bắt đầu thu tăng {@code collectAttempts}; Payment ghép
 * {@code autodebit:{id}:{collectAttempts}} làm khóa idempotency, nên lần thu lại sau thất bại là một lệnh mới, còn
 * cùng một lần thu bị giao lặp vẫn chỉ trừ tiền một lần.
 */
public final class PremiumSchedule {

    private final UUID id;
    private final UUID policyId;
    private final int installmentNo;
    private final LocalDate dueDate;
    private final Money amount;
    private final ScheduleStatus status;
    private final int collectAttempts;
    private final Instant nextAttemptAt;
    private final UUID lastPaymentId;
    private final Instant paidAt;
    private final Long version;
    private final Instant updatedAt;

    private PremiumSchedule(Builder b) {
        this.id = Objects.requireNonNull(b.id, "id");
        this.policyId = Objects.requireNonNull(b.policyId, "policyId");
        if (b.installmentNo <= 0) {
            throw new IllegalArgumentException("installmentNo phải > 0: " + b.installmentNo);
        }
        this.installmentNo = b.installmentNo;
        this.dueDate = Objects.requireNonNull(b.dueDate, "dueDate");
        this.amount = Objects.requireNonNull(b.amount, "amount");
        if (!amount.isPositive()) {
            throw new IllegalArgumentException("Phí kỳ phải dương: " + amount);
        }
        this.status = Objects.requireNonNull(b.status, "status");
        if (b.collectAttempts < 0) {
            throw new IllegalArgumentException("collectAttempts âm: " + b.collectAttempts);
        }
        this.collectAttempts = b.collectAttempts;
        this.nextAttemptAt = b.nextAttemptAt;
        this.lastPaymentId = b.lastPaymentId;
        this.paidAt = b.paidAt;
        // Cùng bất biến với ck_schedule_paid: PAID khi và chỉ khi có paid_at
        if ((status == ScheduleStatus.PAID) != (paidAt != null)) {
            throw new IllegalArgumentException("Kỳ " + id + ": PAID phải đi cùng paidAt");
        }
        this.version = b.version;
        this.updatedAt = Objects.requireNonNull(b.updatedAt, "updatedAt");
    }

    public static Builder restore() {
        return new Builder();
    }

    /** Kỳ cần thu và đã tới lúc thu. Cùng điều kiện với truy vấn của {@code DuePremiumJob} (ix_schedule_collectable). */
    public boolean isDue(Instant now) {
        return (status == ScheduleStatus.SCHEDULED || status == ScheduleStatus.OVERDUE)
                && nextAttemptAt != null
                && !nextAttemptAt.isAfter(now);
    }

    /**
     * Kỳ đã có ít nhất một lần thu thất bại mà chưa trả xong: đang {@code OVERDUE}, hoặc đang được thu lại
     * ({@code COLLECTING} từ lần thứ hai). Hợp đồng còn kỳ như vậy thì chưa ra khỏi ân hạn.
     *
     * <p>Điều kiện này được lặp lại bằng SQL trong adapter persistence; sửa một chỗ phải sửa cả hai.
     */
    public boolean isInArrears() {
        return status == ScheduleStatus.OVERDUE || (status == ScheduleStatus.COLLECTING && collectAttempts > 1);
    }

    /** {@code DuePremiumJob}: chuyển sang {@code COLLECTING}, tăng số lần thu, xóa lịch thu lại. */
    public PremiumSchedule startCollection(Instant now) {
        if (!isDue(now)) {
            throw new InvalidScheduleTransitionException(
                    id, "chưa đến lúc thu (" + status + ", nextAttemptAt=" + nextAttemptAt + ")");
        }
        return copy().status(ScheduleStatus.COLLECTING)
                .collectAttempts(collectAttempts + 1)
                .nextAttemptAt(null)
                .updatedAt(now)
                .build();
    }

    /**
     * Ngân hàng đã trừ tiền cho kỳ này. Nhận cả {@code SCHEDULED}/{@code OVERDUE} chứ không chỉ {@code COLLECTING}:
     * tiền đã bị trừ là sự thật, Policy phải ghi nhận dù sự kiện đến theo kênh nào.
     */
    public PremiumSchedule markPaid(UUID paymentId, Instant paidAt, Instant now) {
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(paidAt, "paidAt");
        if (status == ScheduleStatus.PAID || status == ScheduleStatus.CANCELLED) {
            throw new InvalidScheduleTransitionException(id, "không đánh dấu PAID được từ " + status);
        }
        return copy().status(ScheduleStatus.PAID)
                .lastPaymentId(paymentId)
                .paidAt(paidAt)
                .nextAttemptAt(null)
                .updatedAt(now)
                .build();
    }

    /**
     * Lần thu đang chạy thất bại: {@code COLLECTING → OVERDUE}.
     *
     * @param nextAttemptAt lúc job được thu lại; {@code null} = không tự thu lại (lỗi không retry được, hết số lần, hoặc
     *     quá ân hạn), chỉ còn kênh thu thủ công
     */
    public PremiumSchedule markOverdue(UUID paymentId, Instant nextAttemptAt, Instant now) {
        Objects.requireNonNull(paymentId, "paymentId");
        if (status != ScheduleStatus.COLLECTING) {
            throw new InvalidScheduleTransitionException(id, "chỉ kỳ COLLECTING mới chuyển OVERDUE, đang " + status);
        }
        return copy().status(ScheduleStatus.OVERDUE)
                .lastPaymentId(paymentId)
                .nextAttemptAt(nextAttemptAt)
                .updatedAt(now)
                .build();
    }

    /**
     * Một lần thu thủ công (MANUAL_API) cho kỳ đang {@code OVERDUE} lại thất bại. Giữ nguyên lịch tự thu lại: lần thu
     * tay của khách không làm dời hay hủy lịch của ngân hàng.
     */
    public PremiumSchedule recordFailedRecollection(UUID paymentId, Instant now) {
        Objects.requireNonNull(paymentId, "paymentId");
        if (status != ScheduleStatus.OVERDUE) {
            throw new InvalidScheduleTransitionException(id, "chỉ áp dụng cho kỳ OVERDUE, đang " + status);
        }
        return copy().lastPaymentId(paymentId).updatedAt(now).build();
    }

    /**
     * Tiền bị trừ cho một kỳ đã hủy (ADR-0013: Payment không thấy trạng thái bên Policy). Giữ {@code CANCELLED}, chỉ
     * ghi lại payment để vận hành hoàn tiền; không đổi thành {@code PAID} vì kỳ này không còn nghĩa vụ đóng phí.
     */
    public PremiumSchedule recordPaymentAfterCancellation(UUID paymentId, Instant now) {
        Objects.requireNonNull(paymentId, "paymentId");
        if (status != ScheduleStatus.CANCELLED) {
            throw new InvalidScheduleTransitionException(id, "chỉ áp dụng cho kỳ CANCELLED, đang " + status);
        }
        return copy().lastPaymentId(paymentId).updatedAt(now).build();
    }

    public boolean isPaidBy(UUID paymentId) {
        return status == ScheduleStatus.PAID && Objects.equals(lastPaymentId, paymentId);
    }

    private Builder copy() {
        return new Builder()
                .id(id)
                .policyId(policyId)
                .installmentNo(installmentNo)
                .dueDate(dueDate)
                .amount(amount)
                .status(status)
                .collectAttempts(collectAttempts)
                .nextAttemptAt(nextAttemptAt)
                .lastPaymentId(lastPaymentId)
                .paidAt(paidAt)
                .version(version)
                .updatedAt(updatedAt);
    }

    public UUID id() {
        return id;
    }

    public UUID policyId() {
        return policyId;
    }

    public int installmentNo() {
        return installmentNo;
    }

    public LocalDate dueDate() {
        return dueDate;
    }

    public Money amount() {
        return amount;
    }

    public ScheduleStatus status() {
        return status;
    }

    public int collectAttempts() {
        return collectAttempts;
    }

    public Instant nextAttemptAt() {
        return nextAttemptAt;
    }

    public UUID lastPaymentId() {
        return lastPaymentId;
    }

    public Instant paidAt() {
        return paidAt;
    }

    public Long version() {
        return version;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    @Override
    public String toString() {
        return "PremiumSchedule[" + id + ", policy " + policyId + ", kỳ " + installmentNo + ", " + status
                + ", lần thu " + collectAttempts + "]";
    }

    /** Builder dùng khi dựng lại từ DB và trong test; chuyển trạng thái đi qua các method nghiệp vụ ở trên. */
    public static final class Builder {
        private UUID id;
        private UUID policyId;
        private int installmentNo;
        private LocalDate dueDate;
        private Money amount;
        private ScheduleStatus status;
        private int collectAttempts;
        private Instant nextAttemptAt;
        private UUID lastPaymentId;
        private Instant paidAt;
        private Long version;
        private Instant updatedAt;

        private Builder() {}

        public Builder id(UUID id) {
            this.id = id;
            return this;
        }

        public Builder policyId(UUID policyId) {
            this.policyId = policyId;
            return this;
        }

        public Builder installmentNo(int installmentNo) {
            this.installmentNo = installmentNo;
            return this;
        }

        public Builder dueDate(LocalDate dueDate) {
            this.dueDate = dueDate;
            return this;
        }

        public Builder amount(Money amount) {
            this.amount = amount;
            return this;
        }

        public Builder status(ScheduleStatus status) {
            this.status = status;
            return this;
        }

        public Builder collectAttempts(int collectAttempts) {
            this.collectAttempts = collectAttempts;
            return this;
        }

        public Builder nextAttemptAt(Instant nextAttemptAt) {
            this.nextAttemptAt = nextAttemptAt;
            return this;
        }

        public Builder lastPaymentId(UUID lastPaymentId) {
            this.lastPaymentId = lastPaymentId;
            return this;
        }

        public Builder paidAt(Instant paidAt) {
            this.paidAt = paidAt;
            return this;
        }

        public Builder version(Long version) {
            this.version = version;
            return this;
        }

        public Builder updatedAt(Instant updatedAt) {
            this.updatedAt = updatedAt;
            return this;
        }

        public PremiumSchedule build() {
            return new PremiumSchedule(this);
        }
    }
}
