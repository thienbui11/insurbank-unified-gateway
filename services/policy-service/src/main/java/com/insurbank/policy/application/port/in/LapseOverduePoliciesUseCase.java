package com.insurbank.policy.application.port.in;

/** Chuyển hợp đồng {@code GRACE} đã quá ân hạn sang {@code LAPSED} (ADR-0014). */
public interface LapseOverduePoliciesUseCase {

    LapseRunResult lapseExpiredGracePolicies();

    /**
     * @param examined số hợp đồng ứng viên đã xét
     * @param lapsed số hợp đồng đã chuyển {@code LAPSED}
     * @param errors số hợp đồng lỗi (xung đột, DB), sẽ được xét lại ở lần chạy sau
     */
    record LapseRunResult(int examined, int lapsed, int errors) {}
}
