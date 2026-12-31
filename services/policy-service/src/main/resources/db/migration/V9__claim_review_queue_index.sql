-- =====================================================================
-- Policy Service - V9: HÀNG CHỜ DUYỆT HỒ SƠ
-- Thiết kế: docs/plans/2026-12-31-claim-review-queue-design.md, mục 6.
-- GET /v1/claims?status=AWAITING_REVIEW đọc hết hồ sơ đang chờ để đếm và xếp thứ tự. Index một phần giữ chi phí đó
-- theo số hồ sơ đang chờ, không theo số hồ sơ đã có: hồ sơ đã quyết định không nằm trong index.
--
-- CREATE INDEX thường (không CONCURRENTLY): chặn ghi trong lúc tạo, đo được 62 ms với 102.000 hồ sơ. Chỉ thêm index
-- nên bản code liền trước chạy bình thường (ADR-0021).
-- =====================================================================
CREATE INDEX ix_claim_submission_awaiting ON policy.claim_submission (created_at, id)
    WHERE status = 'AWAITING_REVIEW';
