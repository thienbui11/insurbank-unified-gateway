-- =====================================================================
-- Payment Service - V11: chi lại khi lệnh chi bồi thường thất bại (ADR-0023)
-- Mỗi lần chi lại là một lệnh mới: id là external_ref gửi ngân hàng, gửi lại mã cũ chỉ nhận lại lời từ chối cũ.
-- Luật V8 "mỗi claim tối đa một lệnh chi" thành "mỗi claim tối đa một lệnh chi CHƯA THẤT BẠI".
--
-- Chạy được với bản code liền trước (ADR-0021): cột mới cho phép NULL, lệnh chi lần đầu đạt cả hai CHECK.
-- Index tạo thường, không CONCURRENTLY như V6, V7: bảng nhỏ (một dòng cho mỗi hồ sơ được duyệt).
-- =====================================================================
ALTER TABLE payment.disbursement
    ADD COLUMN retry_of     UUID REFERENCES payment.disbursement(id),  -- lệnh FAILED được chi lại; NULL = lần đầu
    ADD COLUMN requested_by VARCHAR(64),                               -- sub của người bấm; NULL = lần đầu, tự động
    DROP CONSTRAINT ck_disbursement_key,
    ADD CONSTRAINT ck_disbursement_key CHECK (idempotency_key =
        CASE WHEN retry_of IS NULL THEN 'claim:' || claim_id ELSE 'retry:' || retry_of END),
    ADD CONSTRAINT ck_disbursement_requested_by CHECK ((retry_of IS NULL) = (requested_by IS NULL));

-- CHỐT CUỐI chống chi trùng cho mọi đường vào, kể cả code sai hay câu SQL tay. Viết "khác FAILED" thay vì liệt kê
-- trạng thái: trạng thái thêm sau này mặc định bị chặn. uq_disbursement_idempotency (V8) vẫn giữ: một lệnh thất bại chỉ
-- sinh một lệnh chi lại.
CREATE UNIQUE INDEX uq_disbursement_active_per_claim ON payment.disbursement (claim_id) WHERE status <> 'FAILED';

-- Đếm lệnh thất bại chưa ai xử lý, đọc ở mỗi lần Prometheus scrape
CREATE INDEX ix_disbursement_failed ON payment.disbursement (id) WHERE status = 'FAILED';

-- GET /v1/disbursements?claimId= trả mọi lần chi; index một phần ở trên không phủ lệnh FAILED
CREATE INDEX ix_disbursement_claim ON payment.disbursement (claim_id);
