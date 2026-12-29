-- =====================================================================
-- Policy Service - V8: MỘT NGƯỜI KHÔNG CHI ĐƯỢC HỒ SƠ MỘT MÌNH (ADR-0022)
-- Hai lối chi, hai ràng buộc. Pod bản cũ còn chạy lúc triển khai hay sau khi quay lui (ADR-0021) chưa biết luật
-- này: database từ chối, transaction quay lui, không chi.
--
-- NOT VALID: không kiểm dòng có sẵn lúc migrate. Hồ sơ đã chi sai trước V8 là bằng chứng kiểm toán, không sửa,
-- cũng không được làm hỏng lần triển khai. Lưu ý: PostgreSQL vẫn kiểm một dòng cũ khi dòng đó bị UPDATE, nên lần
-- bổ sung dữ liệu sau này phải bỏ qua chúng. Câu tìm chúng nằm trong ADR-0022.
-- =====================================================================

-- 1. /review: người nộp không quyết định hồ sơ của mình. reviewed_by là sub người duyệt hoặc 'system:...'.
ALTER TABLE policy.claim_submission ADD CONSTRAINT ck_claim_submission_four_eyes
    CHECK (reviewed_by IS NULL OR reviewed_by <> submitted_by) NOT VALID;

-- 2. /approval: claim do người duyệt chi phải đi từ một hồ sơ đã nộp. client_id này do code đặt
--    (SubmissionClaimKeys.CLIENT_ID); gọi thẳng API thì client_id là azp của token.
ALTER TABLE policy.claim ADD CONSTRAINT ck_claim_manual_from_submission
    CHECK (approved_by = 'system:auto' OR client_id = 'policy:claim-submission') NOT VALID;
