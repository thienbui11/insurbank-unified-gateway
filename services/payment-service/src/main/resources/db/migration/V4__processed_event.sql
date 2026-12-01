-- =====================================================================
-- Payment Service - V4: Inbox cho PremiumDueConsumer (ADR-0005)
-- =====================================================================
CREATE TABLE payment.processed_event (
    consumer_group  VARCHAR(100) NOT NULL,
    event_id        UUID         NOT NULL,
    processed_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer_group, event_id)
);
