-- =====================================================================
-- Payment Service - V7: index tra payment mới nhất của một kỳ phí, mọi trạng thái (ADR-0013)
--   POST /v1/payments (MANUAL_API) lấy dữ liệu kỳ phí từ payment FAILED gần nhất của kỳ.
--   uq_payment_active_per_installment là partial index (không có FAILED) nên không dùng được.
-- CONCURRENTLY: không khóa ghi bảng payment. Chạy ngoài transaction như V6
-- (cần spring.flyway.postgresql.transactional-lock=false).
-- =====================================================================
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_payment_schedule
    ON payment.payment (premium_schedule_id, created_at DESC);
