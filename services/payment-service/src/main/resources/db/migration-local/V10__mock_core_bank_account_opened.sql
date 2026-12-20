-- =====================================================================
-- Payment Service - V10: NGÀY MỞ TÀI KHOẢN CỦA NGÂN HÀNG GIẢ LẬP (chỉ profile local/test)
-- Đặc trưng accountAgeDays cho thẩm định bồi thường (Tuần 10, ca H5).
-- NULL = ngân hàng không cho biết ngày mở -> accountAgeDays = null (AI bỏ qua phần tuổi tài khoản).
-- Version V10 nằm ở db/migration-local nên migration production tiếp theo của Payment là V11
-- (Flyway gộp hai location, version không được trùng).
-- =====================================================================
ALTER TABLE mock_core_bank.account ADD COLUMN opened_on DATE NULL;
