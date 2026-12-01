-- =====================================================================
-- Payment Service - V5: NGÂN HÀNG GIẢ LẬP (G6)
-- Chỉ chạy ở profile local/test: spring.flyway.locations thêm classpath:db/migration-local.
-- Production thay bằng API core banking thật.
-- =====================================================================
CREATE SCHEMA IF NOT EXISTS mock_core_bank;

CREATE TABLE mock_core_bank.account (
    id            UUID          PRIMARY KEY,
    customer_ref  VARCHAR(64)   NOT NULL,
    account_ref   VARCHAR(64)   NOT NULL UNIQUE,              -- = debit_account_ref bên Policy/Payment
    currency      CHAR(3)       NOT NULL,
    balance       NUMERIC(19,2) NOT NULL CHECK (balance >= 0), -- DB cấm số dư âm, kể cả khi code sai
    status        VARCHAR(10)   NOT NULL CHECK (status IN ('ACTIVE','FROZEN','CLOSED')),
    version       BIGINT        NOT NULL DEFAULT 0,
    updated_at    TIMESTAMPTZ   NOT NULL DEFAULT now()
);
CREATE INDEX ix_account_customer ON mock_core_bank.account (customer_ref);

-- Idempotency phía ngân hàng: mỗi external_ref chỉ trừ tiền một lần.
-- Bảng nhỏ, không partition: PostgreSQL không cho UNIQUE trên bảng partition nếu không chứa cột partition.
CREATE TABLE mock_core_bank.debit_request (
    external_ref    UUID          PRIMARY KEY,                -- = payment.id
    account_id      UUID          NOT NULL REFERENCES mock_core_bank.account(id),
    amount          NUMERIC(19,2) NOT NULL,
    result          VARCHAR(20)   NOT NULL
                    CHECK (result IN ('PROCESSING','SUCCEEDED','INSUFFICIENT_FUNDS','ACCOUNT_BLOCKED')),
    bank_reference  VARCHAR(64),
    created_at      TIMESTAMPTZ   NOT NULL DEFAULT now()
);

-- Sổ cái chia partition theo tháng: truy vấn 3 tháng cho cross-sell chỉ chạm 3-4 partition.
CREATE TABLE mock_core_bank.ledger_entry (
    id             BIGINT        GENERATED ALWAYS AS IDENTITY,
    account_id     UUID          NOT NULL,
    direction      CHAR(1)       NOT NULL CHECK (direction IN ('D','C')),   -- Debit / Credit
    amount         NUMERIC(19,2) NOT NULL CHECK (amount > 0),
    balance_after  NUMERIC(19,2) NOT NULL,
    category       VARCHAR(30)   NOT NULL,                    -- SALARY, PREMIUM, HOSPITAL, FUEL, TRAVEL, EDUCATION...
    merchant_name  VARCHAR(100),
    external_ref   UUID,
    booked_at      TIMESTAMPTZ   NOT NULL,
    PRIMARY KEY (id, booked_at)                               -- PK bảng partition phải chứa partition key
) PARTITION BY RANGE (booked_at);

-- Partition cho dữ liệu demo (09/2026 - 02/2027). Job hoặc pg_partman tạo trước các tháng sau.
CREATE TABLE mock_core_bank.ledger_entry_2026_09 PARTITION OF mock_core_bank.ledger_entry
    FOR VALUES FROM ('2026-09-01') TO ('2026-10-01');
CREATE TABLE mock_core_bank.ledger_entry_2026_10 PARTITION OF mock_core_bank.ledger_entry
    FOR VALUES FROM ('2026-10-01') TO ('2026-11-01');
CREATE TABLE mock_core_bank.ledger_entry_2026_11 PARTITION OF mock_core_bank.ledger_entry
    FOR VALUES FROM ('2026-11-01') TO ('2026-12-01');
CREATE TABLE mock_core_bank.ledger_entry_2026_12 PARTITION OF mock_core_bank.ledger_entry
    FOR VALUES FROM ('2026-12-01') TO ('2027-01-01');
CREATE TABLE mock_core_bank.ledger_entry_2027_01 PARTITION OF mock_core_bank.ledger_entry
    FOR VALUES FROM ('2027-01-01') TO ('2027-02-01');
CREATE TABLE mock_core_bank.ledger_entry_2027_02 PARTITION OF mock_core_bank.ledger_entry
    FOR VALUES FROM ('2027-02-01') TO ('2027-03-01');
-- Lưới an toàn: ghi nhận dòng ngoài phạm vi thay vì lỗi; giám sát để tạo partition kịp thời.
CREATE TABLE mock_core_bank.ledger_entry_default PARTITION OF mock_core_bank.ledger_entry DEFAULT;

CREATE INDEX ix_ledger_account_time ON mock_core_bank.ledger_entry (account_id, booked_at DESC);

-- Truy vấn tổng hợp 3 tháng cho Cross-sell (BuildTransactionSummaryUseCase):
--   SELECT category, count(*) AS txn_count, sum(amount) AS total_amount, max(booked_at) AS last_txn_at
--   FROM mock_core_bank.ledger_entry
--   WHERE account_id = ANY(:accountIds) AND direction = 'D'
--     AND booked_at >= now() - INTERVAL '3 months'
--   GROUP BY category ORDER BY total_amount DESC;
-- Chỉ gửi bản tổng hợp sang AI Service (data minimization).
