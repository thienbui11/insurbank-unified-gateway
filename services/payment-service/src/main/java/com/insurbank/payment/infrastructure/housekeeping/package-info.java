/**
 * HousekeepingJob: dọn outbox_event SENT, processed_event và idempotency_key quá hạn lưu, xóa theo lô (ADR-0006,
 * ADR-0011, V6).
 */
package com.insurbank.payment.infrastructure.housekeeping;
