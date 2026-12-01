-- =====================================================================
-- Payment Service - V2: Idempotency-Key (ADR-0006)
-- Bước 1 của use case, transaction riêng, commit ngay để request song song nhìn thấy:
--   INSERT INTO payment.idempotency_key
--          (client_id, idem_key, request_hash, status, locked_until, expires_at)
--   VALUES (:clientId, :key, :hash, 'IN_PROGRESS',
--           now() + INTERVAL '30 seconds', now() + INTERVAL '24 hours')
--   ON CONFLICT (client_id, idem_key) DO NOTHING
--   RETURNING idem_key;
-- =====================================================================
CREATE TABLE payment.idempotency_key (
    client_id        VARCHAR(64)  NOT NULL,                   -- từ JWT (azp/sub), KHÔNG tin header client gửi
    idem_key         VARCHAR(128) NOT NULL,                   -- header Idempotency-Key, hoặc autodebit:{scheduleId}:{attempt}
    request_hash     CHAR(64)     NOT NULL,                   -- SHA-256(method + path + body chuẩn hóa)
    status           VARCHAR(12)  NOT NULL CHECK (status IN ('IN_PROGRESS','COMPLETED')),
    locked_until     TIMESTAMPTZ  NOT NULL,                   -- lease: quá hạn = request trước đã chết, cho tiếp quản
    response_status  SMALLINT,
    response_body    JSONB,
    resource_id      UUID,                                    -- payment.id
    created_at       TIMESTAMPTZ  NOT NULL DEFAULT now(),
    expires_at       TIMESTAMPTZ  NOT NULL,                   -- created_at + 24h, job dọn theo lô
    PRIMARY KEY (client_id, idem_key),
    CONSTRAINT ck_idem_completed CHECK (status <> 'COMPLETED' OR response_status IS NOT NULL)
);
CREATE INDEX ix_idem_expires ON payment.idempotency_key (expires_at);
