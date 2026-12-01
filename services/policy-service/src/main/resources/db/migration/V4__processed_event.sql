-- =====================================================================
-- Policy Service - V4: Inbox, chống xử lý một sự kiện hai lần (ADR-0005)
-- Ghi cùng transaction với UPDATE premium_schedule SET status = 'PAID' ...
-- =====================================================================
CREATE TABLE policy.processed_event (
    consumer_group  VARCHAR(100) NOT NULL,
    event_id        UUID         NOT NULL,
    processed_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer_group, event_id)
);
