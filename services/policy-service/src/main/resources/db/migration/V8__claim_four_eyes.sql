-- =====================================================================
-- Policy Service - V8: NGƯỜI NỘP KHÔNG QUYẾT ĐỊNH HỒ SƠ CỦA MÌNH (ADR-0022)
-- reviewed_by là sub người duyệt, hoặc 'system:...' khi máy quyết định, nên không bao giờ trùng sub người nộp.
-- NOT VALID: chỉ kiểm dòng ghi từ nay về sau. Hồ sơ đã tự duyệt trước V8 là bằng chứng kiểm toán, không sửa,
-- cũng không được làm hỏng lần triển khai. Tìm chúng: SELECT ... WHERE reviewed_by = submitted_by.
-- Pod bản cũ còn chạy lúc triển khai (ADR-0021): tự duyệt ở đó bị ràng buộc này từ chối, transaction quay lui.
-- =====================================================================

ALTER TABLE policy.claim_submission ADD CONSTRAINT ck_claim_submission_four_eyes
    CHECK (reviewed_by IS NULL OR reviewed_by <> submitted_by) NOT VALID;
