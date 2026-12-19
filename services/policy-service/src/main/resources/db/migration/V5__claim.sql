-- =====================================================================
-- Policy Service - V5: hạn mức bồi thường và claim đã quyết định (Tuần 9)
-- Thiết kế: docs/plans/2026-12-18-claim-payout-week9-design.md, mục 3.
-- Quy ước: docs/adr/0008-data-conventions.md (G1-G7)
-- =====================================================================

-- Hạn mức năm theo quyền lợi của từng sản phẩm. Dữ liệu tham chiếu, nạp bằng seed như policy.product.
-- Bản sao có chủ ý của bảng quyền lợi bên AI Service: Java quyết định tiền, không chia sẻ code với Python.
-- Quyền lợi không có dòng ở đây thì không được duyệt chi (không hiểu là không giới hạn).
CREATE TABLE policy.product_benefit_limit (
    product_code  VARCHAR(32)   NOT NULL REFERENCES policy.product(code),
    benefit       VARCHAR(20)   NOT NULL CHECK (benefit IN ('INPATIENT','OUTPATIENT','MOTOR')),
    limit_basis   VARCHAR(20)   NOT NULL CHECK (limit_basis IN ('FIXED','SUM_INSURED','NONE')),
    annual_limit  NUMERIC(19,2) CHECK (annual_limit > 0),     -- chỉ có khi FIXED
    currency      CHAR(3)       NOT NULL DEFAULT 'VND',
    created_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT pk_product_benefit_limit PRIMARY KEY (product_code, benefit),
    CONSTRAINT ck_benefit_limit_fixed CHECK ((limit_basis = 'FIXED') = (annual_limit IS NOT NULL))
);

-- Hạn mức đã dùng theo hợp đồng, quyền lợi, năm hợp đồng [period_start, period_end).
-- Sinh lười ở claim đầu tiên của năm (INSERT ... ON CONFLICT DO NOTHING); limit_amount chụp lúc tạo.
-- Mọi thay đổi diễn ra khi đã khóa dòng policy (FOR NO KEY UPDATE); CHECK used <= limit là lưới an toàn cuối.
CREATE TABLE policy.claim_limit (
    policy_id     UUID          NOT NULL REFERENCES policy.policy(id),
    benefit       VARCHAR(20)   NOT NULL CHECK (benefit IN ('INPATIENT','OUTPATIENT','MOTOR')),
    period_start  DATE          NOT NULL,
    period_end    DATE          NOT NULL,
    limit_amount  NUMERIC(19,2) NOT NULL CHECK (limit_amount > 0),
    used_amount   NUMERIC(19,2) NOT NULL DEFAULT 0,
    currency      CHAR(3)       NOT NULL,
    version       BIGINT        NOT NULL DEFAULT 0,           -- optimistic lock, phòng thủ thêm sau khóa policy
    created_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
    updated_at    TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT pk_claim_limit PRIMARY KEY (policy_id, benefit, period_start),
    CONSTRAINT ck_claim_limit_used CHECK (used_amount >= 0 AND used_amount <= limit_amount),
    CONSTRAINT ck_claim_limit_period CHECK (period_end > period_start)
);

-- Claim đã được Java quyết định. Mỗi claim_id quyết định đúng một lần; không UPDATE sau khi ghi.
-- Bên AI, claim_assessments là báo cáo đề xuất; hai bên nối nhau bằng assessment_id logic, không FK chéo (G4).
CREATE TABLE policy.claim (
    id                     UUID          PRIMARY KEY,         -- UUIDv7 sinh ở app (G2)
    claim_id               VARCHAR(40)   NOT NULL,            -- mã hồ sơ nghiệp vụ, VD CLM-2026-1302
    policy_id              UUID          NOT NULL REFERENCES policy.policy(id),
    benefit                VARCHAR(20)   NOT NULL CHECK (benefit IN ('INPATIENT','OUTPATIENT','MOTOR')),
    event_date             DATE          NOT NULL,            -- ngày nhập viện / tai nạn
    client_id              VARCHAR(64)   NOT NULL,            -- từ JWT (azp/sub), không từ header client
    idempotency_key        VARCHAR(128)  NOT NULL,
    request_hash           CHAR(64)      NOT NULL,            -- SHA-256 nội dung chuẩn hóa
    status                 VARCHAR(20)   NOT NULL CHECK (status IN ('APPROVED','REJECTED')),
    decision               VARCHAR(20)   NOT NULL CHECK (decision IN ('APPROVE','PARTIAL','REJECT')),
    rejection_reason       VARCHAR(40),                       -- VD LIMIT_EXHAUSTED
    claimed_amount         NUMERIC(19,2) NOT NULL,
    proposed_amount        NUMERIC(19,2) NOT NULL,            -- số AI đề xuất
    approved_amount        NUMERIC(19,2) NOT NULL,            -- số Java chốt = min(đề xuất, hạn mức còn lại)
    currency               CHAR(3)       NOT NULL,
    limit_period_start     DATE,                              -- dòng claim_limit đã đối chiếu; NULL = không hạn mức năm
    remaining_limit_after  NUMERIC(19,2),                     -- hạn mức còn lại ngay sau quyết định
    cited_clauses          TEXT[]        NOT NULL,
    fraud_score            SMALLINT      NOT NULL,
    assessment_id          UUID,                              -- báo cáo thẩm định bên AI Service
    approved_by            VARCHAR(64)   NOT NULL,            -- 'system:auto' hoặc id người duyệt
    decided_at             TIMESTAMPTZ   NOT NULL,
    created_at             TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT uq_claim_claim_id UNIQUE (claim_id),
    CONSTRAINT uq_claim_request_key UNIQUE (client_id, idempotency_key),
    CONSTRAINT ck_claim_amounts CHECK (
        approved_amount >= 0 AND approved_amount <= proposed_amount
        AND proposed_amount > 0 AND proposed_amount <= claimed_amount),
    CONSTRAINT ck_claim_status CHECK ((status = 'APPROVED') = (approved_amount > 0)),
    CONSTRAINT ck_claim_decision CHECK ((status = 'REJECTED') = (decision = 'REJECT')),
    CONSTRAINT ck_claim_rejection CHECK ((status = 'REJECTED') = (rejection_reason IS NOT NULL)),
    CONSTRAINT ck_claim_full_approve CHECK (decision <> 'APPROVE' OR approved_amount = proposed_amount),
    CONSTRAINT ck_claim_limit_trace CHECK ((limit_period_start IS NULL) = (remaining_limit_after IS NULL)),
    CONSTRAINT ck_claim_clauses CHECK (cardinality(cited_clauses) > 0),
    -- Hồ sơ SIU (Fraud Score >= 60) không bao giờ thành claim đã quyết định
    CONSTRAINT ck_claim_fraud_score CHECK (fraud_score BETWEEN 0 AND 59)
);
CREATE INDEX ix_claim_policy ON policy.claim (policy_id, decided_at DESC);
