-- =====================================================================
-- Policy Service - V2: lịch thu phí. Khóa (policy_id, installment_no) duy nhất;
-- premium_schedule.id là thứ Payment dùng để chống thu trùng một kỳ.
-- =====================================================================
CREATE TABLE policy.premium_schedule (
    id                UUID          PRIMARY KEY,
    policy_id         UUID          NOT NULL REFERENCES policy.policy(id),
    installment_no    INT           NOT NULL CHECK (installment_no > 0),
    due_date          DATE          NOT NULL,
    amount            NUMERIC(19,2) NOT NULL CHECK (amount > 0),
    currency          CHAR(3)       NOT NULL,
    status            VARCHAR(20)   NOT NULL
                      CHECK (status IN ('SCHEDULED','COLLECTING','PAID','OVERDUE','CANCELLED')),
    collect_attempts  SMALLINT      NOT NULL DEFAULT 0,       -- số lần đã phát PremiumDue
    next_attempt_at   TIMESTAMPTZ,                            -- lúc job được phép thu (lại)
    last_payment_id   UUID,                                   -- id bên Payment, KHÔNG FK chéo service
    paid_at           TIMESTAMPTZ,
    version           BIGINT        NOT NULL DEFAULT 0,
    created_at        TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at        TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uq_schedule_installment UNIQUE (policy_id, installment_no),
    -- Bất biến ở DB: không có kỳ PAID mà thiếu thời điểm thanh toán (và ngược lại)
    CONSTRAINT ck_schedule_paid CHECK ((status = 'PAID') = (paid_at IS NOT NULL))
);

-- Partial index: DuePremiumJob chỉ quét kỳ cần thu; index nhỏ dù bảng có hàng triệu kỳ đã PAID
CREATE INDEX ix_schedule_collectable
    ON policy.premium_schedule (next_attempt_at)
    WHERE status IN ('SCHEDULED','OVERDUE');

-- Truy vấn DuePremiumJob (nhiều pod chạy song song không thu trùng):
--   SELECT id, policy_id, installment_no, amount, currency, collect_attempts
--   FROM policy.premium_schedule
--   WHERE status IN ('SCHEDULED','OVERDUE') AND next_attempt_at <= now()
--   ORDER BY next_attempt_at
--   LIMIT 200
--   FOR UPDATE SKIP LOCKED;
-- Sau đó, trong cùng transaction: status -> COLLECTING, collect_attempts + 1, ghi outbox PremiumDue.
