-- =====================================================================
-- Payment Service - V8: lệnh chi bồi thường (Tuần 9, PR 9b)
-- Nguồn: sự kiện ClaimApproved của Policy Service. Vòng đời giống payment (ADR-0007):
-- PENDING -> PROCESSING -> SUCCEEDED | FAILED | UNKNOWN; UNKNOWN chờ đối soát, không tự gửi lại.
-- =====================================================================
CREATE TABLE payment.disbursement (
    id                  UUID          PRIMARY KEY,           -- UUIDv7, đồng thời là external_ref gửi ngân hàng
    claim_id            VARCHAR(40)   NOT NULL,              -- mã claim bên Policy, tham chiếu logic, KHÔNG FK
    idempotency_key     VARCHAR(80)   NOT NULL,              -- 'claim:' || claim_id
    policy_id           UUID          NOT NULL,
    source_event_id     UUID          NOT NULL,              -- ClaimApproved.eventId đã tạo lệnh chi
    payout_account_ref  VARCHAR(64)   NOT NULL,              -- token tài khoản nhận tiền, không phải số tài khoản
    amount              NUMERIC(19,2) NOT NULL,
    currency            CHAR(3)       NOT NULL,
    status              VARCHAR(20)   NOT NULL,
    bank_reference      VARCHAR(64),
    failure_code        VARCHAR(40),                         -- ACCOUNT_BLOCKED, ACCOUNT_NOT_FOUND...
    failure_message     VARCHAR(500),
    version             BIGINT        NOT NULL DEFAULT 0,    -- optimistic lock
    created_at          TIMESTAMPTZ   NOT NULL,
    updated_at          TIMESTAMPTZ   NOT NULL,
    completed_at        TIMESTAMPTZ,
    CONSTRAINT ck_disbursement_amount CHECK (amount > 0),
    CONSTRAINT ck_disbursement_status
        CHECK (status IN ('PENDING','PROCESSING','SUCCEEDED','FAILED','UNKNOWN')),
    CONSTRAINT ck_disbursement_key CHECK (idempotency_key = 'claim:' || claim_id),
    CONSTRAINT ck_disbursement_succeeded_ref CHECK ((status = 'SUCCEEDED') = (bank_reference IS NOT NULL)),
    CONSTRAINT ck_disbursement_failed_code CHECK ((status = 'FAILED') = (failure_code IS NOT NULL)),
    CONSTRAINT ck_disbursement_terminal
        CHECK ((status IN ('SUCCEEDED','FAILED')) = (completed_at IS NOT NULL))
);

-- CHỐT CUỐI chống chi trùng (ADR-0006): mỗi claim tối đa một lệnh chi, ở MỌI trạng thái.
-- Khác payment: lệnh chi FAILED không tự tạo lệnh mới, chi lại là thủ tục vận hành có người duyệt.
CREATE UNIQUE INDEX uq_disbursement_idempotency ON payment.disbursement (idempotency_key);

-- Đối soát (PR 9c) chỉ quét lệnh chi treo
CREATE INDEX ix_disbursement_reconcile ON payment.disbursement (updated_at, id)
    WHERE status IN ('PROCESSING','UNKNOWN');

CREATE TABLE payment.disbursement_status_history (
    id               BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    disbursement_id  UUID        NOT NULL REFERENCES payment.disbursement(id),
    from_status      VARCHAR(20),
    to_status        VARCHAR(20) NOT NULL,
    detail           JSONB,                                  -- mã ngân hàng, lý do UNKNOWN
    changed_at       TIMESTAMPTZ NOT NULL
);
CREATE INDEX ix_disbursement_history ON payment.disbursement_status_history (disbursement_id, changed_at);
