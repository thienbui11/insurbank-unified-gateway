-- =====================================================================
-- Policy Service - V3: Transactional Outbox (ADR-0005)
-- Giống hệt bên Payment, chỉ khác schema.
-- =====================================================================
CREATE TABLE policy.outbox_event (
    id              UUID         PRIMARY KEY,                 -- = event_id trong header Kafka
    aggregate_type  VARCHAR(50)  NOT NULL,                    -- 'PremiumSchedule'
    aggregate_id    UUID         NOT NULL,                    -- policy_id: làm Kafka key, giữ thứ tự theo hợp đồng
    event_type      VARCHAR(100) NOT NULL,                    -- 'PremiumDue'
    topic           VARCHAR(200) NOT NULL,
    payload         JSONB        NOT NULL,                    -- relay chuyển sang Avro khi gửi
    headers         JSONB        NOT NULL DEFAULT '{}',       -- traceparent, correlation_id
    status          VARCHAR(10)  NOT NULL DEFAULT 'NEW' CHECK (status IN ('NEW','SENT','FAILED')),
    attempts        SMALLINT     NOT NULL DEFAULT 0,
    last_error      TEXT,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    sent_at         TIMESTAMPTZ
);
CREATE INDEX ix_outbox_pending ON policy.outbox_event (created_at) WHERE status = 'NEW';
