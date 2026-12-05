package com.insurbank.policy.domain.model;

/**
 * Trạng thái kỳ phí ({@code premium_schedule.status}, CHECK ở V2).
 *
 * <pre>
 * SCHEDULED ──job──→ COLLECTING ──PaymentSucceeded──→ PAID
 *                        │  ▲
 *          PaymentFailed ▼  │ job (đến next_attempt_at)
 *                      OVERDUE ──PaymentSucceeded (MANUAL_API)──→ PAID
 * CANCELLED: khi hợp đồng bị hủy.
 * </pre>
 */
public enum ScheduleStatus {
    SCHEDULED,
    COLLECTING,
    PAID,
    OVERDUE,
    CANCELLED
}
