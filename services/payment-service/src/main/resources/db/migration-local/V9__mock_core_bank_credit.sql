-- =====================================================================
-- Payment Service - V9: NGÂN HÀNG GIẢ LẬP nhận lệnh ghi có (chi bồi thường, Tuần 9)
-- Chỉ chạy ở profile local/test (db/migration-local). V8 là migration production của bảng disbursement.
-- =====================================================================

-- Idempotency phía ngân hàng cho lệnh ghi có: mỗi external_ref (= disbursement.id) chỉ ghi có một lần.
-- Tách khỏi debit_request: hai chiều tiền không bao giờ dùng chung một bản ghi idempotency.
CREATE TABLE mock_core_bank.credit_request (
    external_ref    UUID          PRIMARY KEY,
    account_id      UUID          NOT NULL REFERENCES mock_core_bank.account(id),
    amount          NUMERIC(19,2) NOT NULL CHECK (amount > 0),
    result          VARCHAR(20)   NOT NULL CHECK (result IN ('SUCCEEDED','ACCOUNT_BLOCKED')),
    bank_reference  VARCHAR(64),
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT ck_credit_request_ref CHECK ((result = 'SUCCEEDED') = (bank_reference IS NOT NULL))
);
