-- =====================================================================
-- Payment Service - V3: Transactional Outbox (ADR-0005)
-- OutboxRelay:
--   SELECT ... FROM payment.outbox_event WHERE status = 'NEW'
--   ORDER BY created_at LIMIT 100 FOR UPDATE SKIP LOCKED;
--   -> gửi Kafka (acks=all, enable.idempotence=true) -> UPDATE status = 'SENT', sent_at = now()
-- =====================================================================
CREATE TABLE payment.outbox_event (
    id              UUID         PRIMARY KEY,                 -- = event_id trong header Kafka
    aggregate_type  VARCHAR(50)  NOT NULL,                    -- 'Payment'
    aggregate_id    UUID         NOT NULL,                    -- policy_id làm Kafka key -> cùng partition, giữ thứ tự
    event_type      VARCHAR(100) NOT NULL,                    -- 'PaymentSucceeded' | 'PaymentFailed'
    topic           VARCHAR(200) NOT NULL,
    payload         JSONB        NOT NULL,                    -- relay chuyển sang Avro SpecificRecord khi gửi
    headers         JSONB        NOT NULL DEFAULT '{}',       -- traceparent, correlation_id
    status          VARCHAR(10)  NOT NULL DEFAULT 'NEW' CHECK (status IN ('NEW','SENT','FAILED')),
    attempts        SMALLINT     NOT NULL DEFAULT 0,
    last_error      TEXT,
    created_at      TIMESTAMPTZ  NOT NULL DEFAULT now(),
    sent_at         TIMESTAMPTZ
);
CREATE INDEX ix_outbox_pending ON payment.outbox_event (created_at) WHERE status = 'NEW';
