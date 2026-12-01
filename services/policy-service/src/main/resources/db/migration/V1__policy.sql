-- =====================================================================
-- Policy Service - V1: sản phẩm, hợp đồng, lịch sử trạng thái hợp đồng
-- Quy ước: docs/adr/0008-data-conventions.md (G1-G7)
-- =====================================================================
CREATE SCHEMA IF NOT EXISTS policy;

CREATE TABLE policy.product (
    code              VARCHAR(32)  PRIMARY KEY,              -- VD: HEALTH_GOLD, MOTOR_BASIC
    name              VARCHAR(200) NOT NULL,
    line_of_business  VARCHAR(20)  NOT NULL
                      CHECK (line_of_business IN ('HEALTH','MOTOR','LIFE')),
    active            BOOLEAN      NOT NULL DEFAULT TRUE,
    created_at        TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE TABLE policy.policy (
    id                 UUID          PRIMARY KEY,             -- UUIDv7 sinh ở app (G2)
    policy_number      VARCHAR(30)   NOT NULL UNIQUE,         -- số hợp đồng hiển thị cho khách
    product_code       VARCHAR(32)   NOT NULL REFERENCES policy.product(code),
    customer_ref       VARCHAR(64)   NOT NULL,                -- CIF ngân hàng, không lưu PII thô (G7)
    debit_account_ref  VARCHAR(64)   NOT NULL,                -- token tài khoản đã ủy quyền trích nợ (G7)
    status             VARCHAR(20)   NOT NULL
                       CHECK (status IN ('PENDING_ISSUE','ACTIVE','GRACE','LAPSED','CANCELLED','EXPIRED')),
    sum_insured        NUMERIC(19,2) NOT NULL CHECK (sum_insured > 0),
    premium_amount     NUMERIC(19,2) NOT NULL CHECK (premium_amount > 0),
    currency           CHAR(3)       NOT NULL DEFAULT 'VND',
    payment_frequency  VARCHAR(10)   NOT NULL
                       CHECK (payment_frequency IN ('MONTHLY','QUARTERLY','ANNUAL')),
    grace_period_days  SMALLINT      NOT NULL DEFAULT 30 CHECK (grace_period_days BETWEEN 0 AND 90),
    effective_date     DATE          NOT NULL,
    expiry_date        DATE          NOT NULL,
    version            BIGINT        NOT NULL DEFAULT 0,      -- optimistic lock (@Version)
    created_at         TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at         TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT ck_policy_dates CHECK (expiry_date > effective_date)
);
CREATE INDEX ix_policy_customer ON policy.policy (customer_ref);

-- Audit append-only: trả lời "ai đổi trạng thái lúc nào, vì sao"
CREATE TABLE policy.policy_status_history (
    id           BIGINT       GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    policy_id    UUID         NOT NULL REFERENCES policy.policy(id),
    from_status  VARCHAR(20),
    to_status    VARCHAR(20)  NOT NULL,
    reason       VARCHAR(200),
    changed_by   VARCHAR(64)  NOT NULL,                       -- user id hoặc 'system:payment-result'
    changed_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);
CREATE INDEX ix_policy_history ON policy.policy_status_history (policy_id, changed_at DESC);
