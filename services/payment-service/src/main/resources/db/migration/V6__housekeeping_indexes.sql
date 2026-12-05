-- =====================================================================
-- Payment Service - V6: index cho job dọn dữ liệu (ADR-0011, docs/database-schema.md)
--   outbox_event SENT quá 7 ngày, processed_event quá 30 ngày; xóa theo lô.
-- CONCURRENTLY: không khóa ghi trên bảng đang chạy. Flyway tự chạy migration này NGOÀI transaction
-- (PostgreSQL cấm CONCURRENTLY trong transaction), nên file chỉ chứa câu CONCURRENTLY và có IF NOT EXISTS
-- để chạy lại an toàn nếu lần trước dừng giữa chừng.
-- BẮT BUỘC spring.flyway.postgresql.transactional-lock=false (application.yml): với lock mặc định, Flyway giữ một
-- transaction mở và CONCURRENTLY chờ nó kết thúc mãi mãi.
-- =====================================================================

-- Chỉ dòng đã gửi: index nhỏ, không đụng tới đường đi của OutboxRelay (ix_outbox_pending)
CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_outbox_sent_at
    ON payment.outbox_event (sent_at)
    WHERE status = 'SENT';

CREATE INDEX CONCURRENTLY IF NOT EXISTS ix_processed_event_processed_at
    ON payment.processed_event (processed_at);
