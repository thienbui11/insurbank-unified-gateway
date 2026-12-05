package com.insurbank.policy.domain.model;

import com.insurbank.policy.domain.exception.InvalidPolicyTransitionException;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Hợp đồng bảo hiểm, phần cần cho thu phí: định danh, tham chiếu khách hàng/tài khoản (không PII thô, G7), trạng thái
 * và số ngày ân hạn.
 *
 * <p>Bất biến: mỗi lần chuyển trạng thái trả về {@link PolicyTransition} gồm hợp đồng mới và dòng lịch sử, không sửa
 * đối tượng cũ. {@code version} là optimistic lock của dòng {@code policy}: adapter từ chối lưu nếu DB đã đổi.
 */
public final class Policy {

    private final UUID id;
    private final String policyNumber;
    private final String customerRef;
    private final String debitAccountRef;
    private final PolicyStatus status;
    private final int gracePeriodDays;
    private final Long version;
    private final Instant updatedAt;

    private Policy(
            UUID id,
            String policyNumber,
            String customerRef,
            String debitAccountRef,
            PolicyStatus status,
            int gracePeriodDays,
            Long version,
            Instant updatedAt) {
        this.id = Objects.requireNonNull(id, "id");
        this.policyNumber = Objects.requireNonNull(policyNumber, "policyNumber");
        this.customerRef = Objects.requireNonNull(customerRef, "customerRef");
        this.debitAccountRef = Objects.requireNonNull(debitAccountRef, "debitAccountRef");
        this.status = Objects.requireNonNull(status, "status");
        if (gracePeriodDays < 0) {
            throw new IllegalArgumentException("gracePeriodDays âm: " + gracePeriodDays);
        }
        this.gracePeriodDays = gracePeriodDays;
        this.version = version;
        this.updatedAt = Objects.requireNonNull(updatedAt, "updatedAt");
    }

    /** Dựng lại từ dữ liệu đã lưu (adapter persistence, test). */
    public static Policy restore(
            UUID id,
            String policyNumber,
            String customerRef,
            String debitAccountRef,
            PolicyStatus status,
            int gracePeriodDays,
            Long version,
            Instant updatedAt) {
        return new Policy(id, policyNumber, customerRef, debitAccountRef, status, gracePeriodDays, version, updatedAt);
    }

    /** Một kỳ phí vừa thu thất bại: hợp đồng vào thời gian ân hạn, vẫn còn hiệu lực bảo hiểm. */
    public PolicyTransition enterGrace(String reason, String changedBy, Instant at) {
        return moveTo(PolicyStatus.GRACE, PolicyStatus.ACTIVE, reason, changedBy, at);
    }

    /** Hết kỳ nợ trong thời gian ân hạn: hợp đồng hoạt động bình thường trở lại. */
    public PolicyTransition reactivate(String reason, String changedBy, Instant at) {
        return moveTo(PolicyStatus.ACTIVE, PolicyStatus.GRACE, reason, changedBy, at);
    }

    /**
     * Quá thời gian ân hạn mà còn nợ phí: hợp đồng mất hiệu lực. Chỉ đi từ {@code GRACE}, vì kỳ thu thất bại đầu tiên
     * đã đưa hợp đồng vào {@code GRACE} trong cùng transaction. Khôi phục hiệu lực là thủ tục riêng, không tự động.
     */
    public PolicyTransition lapse(String reason, String changedBy, Instant at) {
        return moveTo(PolicyStatus.LAPSED, PolicyStatus.GRACE, reason, changedBy, at);
    }

    private PolicyTransition moveTo(
            PolicyStatus target, PolicyStatus requiredFrom, String reason, String changedBy, Instant at) {
        if (status != requiredFrom) {
            throw new InvalidPolicyTransitionException(id, status, target);
        }
        Policy next = new Policy(id, policyNumber, customerRef, debitAccountRef, target, gracePeriodDays, version, at);
        return new PolicyTransition(next, new PolicyStatusChange(id, status, target, reason, changedBy, at));
    }

    public UUID id() {
        return id;
    }

    public String policyNumber() {
        return policyNumber;
    }

    public String customerRef() {
        return customerRef;
    }

    public String debitAccountRef() {
        return debitAccountRef;
    }

    public PolicyStatus status() {
        return status;
    }

    public int gracePeriodDays() {
        return gracePeriodDays;
    }

    public Long version() {
        return version;
    }

    public Instant updatedAt() {
        return updatedAt;
    }

    /** Không in {@code debitAccountRef}: log không chứa tham chiếu tài khoản. */
    @Override
    public String toString() {
        return "Policy[" + id + ", " + policyNumber + ", " + status + "]";
    }
}
