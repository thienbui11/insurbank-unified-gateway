package com.insurbank.policy.adapter.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/** Ánh xạ {@code policy.premium_schedule} (V2__premium_schedule.sql). Kỳ phí được tạo khi phát hành hợp đồng. */
@Entity
@Table(name = "premium_schedule", schema = "policy")
public class PremiumScheduleJpaEntity {

    @Id
    private UUID id;

    @Column(name = "policy_id", nullable = false, updatable = false)
    private UUID policyId;

    @Column(name = "installment_no", nullable = false, updatable = false)
    private int installmentNo;

    @Column(name = "due_date", nullable = false, updatable = false)
    private LocalDate dueDate;

    @Column(nullable = false, precision = 19, scale = 2, updatable = false)
    private BigDecimal amount;

    /** {@code CHAR(3)}: khai báo kiểu CHAR để Hibernate validate không đòi VARCHAR. */
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, length = 3, updatable = false)
    private String currency;

    @Column(nullable = false, length = 20)
    private String status;

    @Column(name = "collect_attempts", nullable = false)
    private Short collectAttempts;

    @Column(name = "next_attempt_at")
    private Instant nextAttemptAt;

    @Column(name = "last_payment_id")
    private UUID lastPaymentId;

    @Column(name = "paid_at")
    private Instant paidAt;

    @Version
    private Long version;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PremiumScheduleJpaEntity() {}

    public UUID getId() {
        return id;
    }

    public UUID getPolicyId() {
        return policyId;
    }

    public int getInstallmentNo() {
        return installmentNo;
    }

    public LocalDate getDueDate() {
        return dueDate;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public String getCurrency() {
        return currency;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Short getCollectAttempts() {
        return collectAttempts;
    }

    public void setCollectAttempts(Short collectAttempts) {
        this.collectAttempts = collectAttempts;
    }

    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public void setNextAttemptAt(Instant nextAttemptAt) {
        this.nextAttemptAt = nextAttemptAt;
    }

    public UUID getLastPaymentId() {
        return lastPaymentId;
    }

    public void setLastPaymentId(UUID lastPaymentId) {
        this.lastPaymentId = lastPaymentId;
    }

    public Instant getPaidAt() {
        return paidAt;
    }

    public void setPaidAt(Instant paidAt) {
        this.paidAt = paidAt;
    }

    public Long getVersion() {
        return version;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }
}
