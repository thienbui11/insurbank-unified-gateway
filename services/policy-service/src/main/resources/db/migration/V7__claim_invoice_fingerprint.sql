-- =====================================================================
-- Policy Service - V7: MỖI HÓA ĐƠN CHỈ ĐƯỢC CHI MỘT LẦN (ADR-0017, điều khoản SK-6.2)
-- Dấu vân tay = SHA-256 hex của 'v1|<mã số thuế>|<ký hiệu>|<số>' sau chuẩn hóa (InvoiceFingerprint). Không lưu
-- thô: mã số thuế của hộ kinh doanh là số định danh cá nhân của chủ hộ (ADR-0008, G7).
-- Cột mới đều NULL ở dòng cũ nên thêm cột và dựng index gần như tức thì, không cần CONCURRENTLY.
-- =====================================================================

ALTER TABLE policy.claim_submission
    -- NULL: chưa OCR xong, hoặc hồ sơ có từ trước V7
    ADD COLUMN invoice_check       VARCHAR(20) CHECK (invoice_check IN ('VERIFIED','UNVERIFIED','MISSING')),
    ADD COLUMN invoice_fingerprint CHAR(64),
    -- coalesce: so sánh với NULL ra NULL, mà CHECK coi NULL là đạt
    ADD CONSTRAINT ck_claim_submission_invoice
        CHECK ((coalesce(invoice_check, 'MISSING') <> 'MISSING') = (invoice_fingerprint IS NOT NULL));
