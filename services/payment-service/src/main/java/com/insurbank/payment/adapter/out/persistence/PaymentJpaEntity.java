package com.insurbank.payment.adapter.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * Ánh xạ bảng {@code payment.payment} (V1__payment.sql). Tách khỏi domain {@code Payment}: entity có setter và
 * annotation JPA, domain thì không (Hexagonal). {@code ddl-auto: validate} kiểm tra entity khớp migration lúc khởi
 * động.
 */
@Entity
@Table(name = "payment", schema = "payment")
public class PaymentJpaEntity {

    @Id
    private UUID id;

    @Column(name = "policy_id", nullable = false)
    private UUID policyId;

    @Column(name = "premium_schedule_id", nullable = false)
    private UUID premiumScheduleId;

    @Column(name = "installment_no", nullable = false)
    private int installmentNo;

    @Column(name = "customer_ref", nullable = false, length = 64)
    private String customerRef;

    @Column(name = "debit_account_ref", nullable = false, length = 64)
    private String debitAccountRef;

    @Column(nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    /** {@code CHAR(3)}: khai báo kiểu CHAR để Hibernate validate không đòi VARCHAR. */
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, length = 3)
    private String currency;

    @Column(nullable = false, length = 20)
    private String channel;

    @Column(nullable = false, length = 20)
    private String status;

    @Column(name = "bank_reference", length = 64)
    private String bankReference;

    @Column(name = "failure_code", length = 50)
    private String failureCode;

    @Column(name = "failure_message", length = 500)
    private String failureMessage;

    @Column(name = "idempotency_key", nullable = false, length = 128)
    private String idempotencyKey;

    /** Optimistic lock. {@code null} nghĩa là entity mới, Spring Data gọi persist thay vì merge. */
    @Version
    private Long version;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    protected PaymentJpaEntity() {}

    PaymentJpaEntity(UUID id) {
        this.id = id;
    }

    public UUID getId() {
        return id;
    }

    public UUID getPolicyId() {
        return policyId;
    }

    void setPolicyId(UUID policyId) {
        this.policyId = policyId;
    }

    public UUID getPremiumScheduleId() {
        return premiumScheduleId;
    }

    void setPremiumScheduleId(UUID premiumScheduleId) {
        this.premiumScheduleId = premiumScheduleId;
    }

    public int getInstallmentNo() {
        return installmentNo;
    }

    void setInstallmentNo(int installmentNo) {
        this.installmentNo = installmentNo;
    }

    public String getCustomerRef() {
        return customerRef;
    }

    void setCustomerRef(String customerRef) {
        this.customerRef = customerRef;
    }

    public String getDebitAccountRef() {
        return debitAccountRef;
    }

    void setDebitAccountRef(String debitAccountRef) {
        this.debitAccountRef = debitAccountRef;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    void setAmount(BigDecimal amount) {
        this.amount = amount;
    }

    public String getCurrency() {
        return currency;
    }

    void setCurrency(String currency) {
        this.currency = currency;
    }

    public String getChannel() {
        return channel;
    }

    void setChannel(String channel) {
        this.channel = channel;
    }

    public String getStatus() {
        return status;
    }

    void setStatus(String status) {
        this.status = status;
    }

    public String getBankReference() {
        return bankReference;
    }

    void setBankReference(String bankReference) {
        this.bankReference = bankReference;
    }

    public String getFailureCode() {
        return failureCode;
    }

    void setFailureCode(String failureCode) {
        this.failureCode = failureCode;
    }

    public String getFailureMessage() {
        return failureMessage;
    }

    void setFailureMessage(String failureMessage) {
        this.failureMessage = failureMessage;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    void setIdempotencyKey(String idempotencyKey) {
        this.idempotencyKey = idempotencyKey;
    }

    public Long getVersion() {
        return version;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    void setUpdatedAt(Instant updatedAt) {
        this.updatedAt = updatedAt;
    }

    public Instant getCompletedAt() {
        return completedAt;
    }

    void setCompletedAt(Instant completedAt) {
        this.completedAt = completedAt;
    }
}
