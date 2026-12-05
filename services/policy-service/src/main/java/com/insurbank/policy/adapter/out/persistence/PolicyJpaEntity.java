package com.insurbank.policy.adapter.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import java.time.Instant;
import java.util.UUID;

/**
 * Ánh xạ các cột của {@code policy.policy} (V1__policy.sql) mà luồng thu phí cần. Cột chưa dùng (sản phẩm, số tiền
 * bảo hiểm, ngày hiệu lực) không ánh xạ: {@code ddl-auto: validate} chỉ kiểm tra cột đã khai báo, và entity không bao
 * giờ INSERT hợp đồng (phát hành hợp đồng là use case riêng, chưa làm).
 */
@Entity
@Table(name = "policy", schema = "policy")
public class PolicyJpaEntity {

    @Id
    private UUID id;

    @Column(name = "policy_number", nullable = false, length = 30, updatable = false)
    private String policyNumber;

    @Column(name = "customer_ref", nullable = false, length = 64, updatable = false)
    private String customerRef;

    @Column(name = "debit_account_ref", nullable = false, length = 64, updatable = false)
    private String debitAccountRef;

    @Column(nullable = false, length = 20)
    private String status;

    /** {@code SMALLINT}: kiểu {@code Short} để Hibernate validate không đòi INTEGER. */
    @Column(name = "grace_period_days", nullable = false, updatable = false)
    private Short gracePeriodDays;

    /** Optimistic lock (G5): {@code UPDATE ... WHERE id = ? AND version = ?}. */
    @Version
    private Long version;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected PolicyJpaEntity() {}

    public UUID getId() {
        return id;
    }

    public String getPolicyNumber() {
        return policyNumber;
    }

    public String getCustomerRef() {
        return customerRef;
    }

    public String getDebitAccountRef() {
        return debitAccountRef;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Short getGracePeriodDays() {
        return gracePeriodDays;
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
