/**
 * JdbcIdempotencyAdapter: bảng idempotency_key (ADR-0006). Không dùng filter HTTP: use case ghi COMPLETED cùng commit
 * với kết quả trừ tiền (ADR-0007, ADR-0013).
 */
package com.insurbank.payment.infrastructure.idempotency;
