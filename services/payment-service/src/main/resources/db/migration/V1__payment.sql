-- =====================================================================
-- Payment Service - V1: giao dịch thu phí và lịch sử trạng thái
-- Vòng đời: PENDING -> PROCESSING -> SUCCEEDED | FAILED | UNKNOWN (ADR-0007)
-- =====================================================================
CREATE SCHEMA IF NOT EXISTS payment;

CREATE TABLE payment.payment (
    id                   UUID          PRIMARY KEY,           -- UUIDv7, đồng thời là external_ref gửi ngân hàng
    policy_id            UUID          NOT NULL,              -- tham chiếu logic sang Policy, KHÔNG FK
    premium_schedule_id  UUID          NOT NULL,
    installment_no       INT           NOT NULL,
    customer_ref         VARCHAR(64)   NOT NULL,
    debit_account_ref    VARCHAR(64)   NOT NULL,
    amount               NUMERIC(19,2) NOT NULL CHECK (amount > 0),
    currency             CHAR(3)       NOT NULL,
    channel              VARCHAR(20)   NOT NULL CHECK (channel IN ('AUTO_DEBIT','MANUAL_API')),
    status               VARCHAR(20)   NOT NULL
                         CHECK (status IN ('PENDING','PROCESSING','SUCCEEDED','FAILED','UNKNOWN')),
    bank_reference       VARCHAR(64),                         -- mã giao dịch phía ngân hàng
    failure_code         VARCHAR(50),                         -- INSUFFICIENT_FUNDS, ACCOUNT_BLOCKED...
    failure_message      VARCHAR(500),
    idempotency_key      VARCHAR(128)  NOT NULL,              -- để truy vết; chốt chặn thật ở bảng idempotency_key
    version              BIGINT        NOT NULL DEFAULT 0,    -- optimistic lock
    created_at           TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at           TIMESTAMPTZ   NOT NULL DEFAULT now(),
    completed_at         TIMESTAMPTZ,
    CONSTRAINT ck_payment_terminal
        CHECK ((status IN ('SUCCEEDED','FAILED')) = (completed_at IS NOT NULL)),
    CONSTRAINT ck_payment_succeeded_ref
        CHECK (status <> 'SUCCEEDED' OR bank_reference IS NOT NULL)
);

-- CHỐT CUỐI chống trừ trùng (ADR-0006): mỗi kỳ phí tối đa 1 payment "còn hiệu lực".
-- FAILED không nằm trong điều kiện -> thu lại sau khi thất bại vẫn tạo được payment mới.
-- UNKNOWN nằm trong điều kiện -> không ai tạo payment mới cho tới khi đối soát xong.
CREATE UNIQUE INDEX uq_payment_active_per_installment
    ON payment.payment (premium_schedule_id)
    WHERE status IN ('PENDING','PROCESSING','SUCCEEDED','UNKNOWN');

CREATE INDEX ix_payment_policy ON payment.payment (policy_id, created_at DESC);

-- Job đối soát chỉ quét giao dịch treo
CREATE INDEX ix_payment_reconcile ON payment.payment (updated_at)
    WHERE status IN ('PENDING','PROCESSING','UNKNOWN');

CREATE TABLE payment.payment_status_history (
    id           BIGINT      GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id   UUID        NOT NULL REFERENCES payment.payment(id),
    from_status  VARCHAR(20),
    to_status    VARCHAR(20) NOT NULL,
    detail       JSONB,                                       -- mã lỗi ngân hàng, thời gian phản hồi
    changed_at   TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX ix_payment_history ON payment.payment_status_history (payment_id, changed_at);
