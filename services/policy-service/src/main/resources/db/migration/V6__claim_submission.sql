-- =====================================================================
-- Policy Service - V6: HỒ SƠ BỒI THƯỜNG NỘP QUA WEB (Tuần 10, PR 10a)
-- Thiết kế: docs/plans/2026-12-21-claim-submission-week10-design.md, mục 5.
-- claim_submission là vòng đời hồ sơ (OCR -> thẩm định -> duyệt); policy.claim (V5) vẫn là dòng quyết định
-- tiền có trừ hạn mức. Hai bảng nối nhau bằng claim_id.
-- =====================================================================

-- Phiên bản bộ điều khoản AI dùng để thẩm định (productVersion). NULL = không nộp được hồ sơ, không đoán.
ALTER TABLE policy.product ADD COLUMN rules_version VARCHAR(40);
-- Sản phẩm demo được nạp bằng seed; hai UPDATE này chỉ có tác dụng với DB đã seed trước V6.
UPDATE policy.product SET rules_version = 'SK-2026.1' WHERE code = 'HEALTH_GOLD';
UPDATE policy.product SET rules_version = 'XE-2026.1' WHERE code = 'MOTOR_BASIC';

CREATE TABLE policy.claim_submission (
    id                      UUID          PRIMARY KEY,            -- UUIDv7 sinh ở app (G2)
    claim_id                VARCHAR(40)   NOT NULL,               -- 'CLM-' || yyyy || '-' || 12 hex cuối của UUIDv7
    policy_id               UUID          NOT NULL REFERENCES policy.policy(id),
    benefit                 VARCHAR(20)   NOT NULL CHECK (benefit IN ('INPATIENT','OUTPATIENT','MOTOR')),
    event_date              DATE          NOT NULL,
    invoice_type            VARCHAR(20)   NOT NULL CHECK (invoice_type IN ('HOSPITAL','GARAGE')),
    incident                JSONB,                                -- dữ kiện sự cố xe người nhập khai, không PII
    client_id               VARCHAR(64)   NOT NULL,               -- từ JWT (azp/sub), không từ header client
    idempotency_key         VARCHAR(128)  NOT NULL,
    request_hash            CHAR(64)      NOT NULL,               -- SHA-256 trường chuẩn hóa + SHA-256 ảnh
    submitted_by            VARCHAR(64)   NOT NULL,               -- sub của người nhập
    status                  VARCHAR(20)   NOT NULL CHECK (status IN
                                ('OCR_PENDING','ASSESSING','AWAITING_REVIEW','APPROVED','REJECTED','FAILED')),
    ocr_job_id              UUID          NOT NULL,               -- job OCR bên AI Service (không lưu ảnh, không lưu JSON OCR)
    assessment_id           UUID,
    assessment              JSONB,                                -- nguyên văn ClaimAssessment AI trả: bằng chứng kiểm toán
    behavior_status         VARCHAR(20)   CHECK (behavior_status IN ('PROVIDED','UNAVAILABLE')),
    failure_code            VARCHAR(60),                          -- VD AI_UNAVAILABLE, claim-ocr-result-purged
    rejection_reason        VARCHAR(40)   CHECK (rejection_reason IN
                                ('AI_REJECTED','LIMIT_EXHAUSTED','REVIEWER_REJECTED')),
    attempts                INT           NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at         TIMESTAMPTZ,
    lease_token             UUID,                                 -- pod đang xử lý (ClaimSubmissionJob)
    lease_until             TIMESTAMPTZ,
    review_client_id        VARCHAR(64),                          -- idempotency của POST /review
    review_idempotency_key  VARCHAR(128),
    review_request_hash     CHAR(64),
    reviewed_by             VARCHAR(64),                          -- sub người duyệt
    decided_at              TIMESTAMPTZ,
    version                 BIGINT        NOT NULL DEFAULT 0,
    created_at              TIMESTAMPTZ   NOT NULL,
    updated_at              TIMESTAMPTZ   NOT NULL,
    CONSTRAINT uq_claim_submission_claim_id UNIQUE (claim_id),
    CONSTRAINT uq_claim_submission_request_key UNIQUE (client_id, idempotency_key),
    -- NULL khác NULL trong UNIQUE: hồ sơ chưa duyệt không đụng nhau; một khóa duyệt chỉ dùng cho một hồ sơ
    CONSTRAINT uq_claim_submission_review_key UNIQUE (review_client_id, review_idempotency_key),
    CONSTRAINT ck_claim_submission_failed CHECK ((status = 'FAILED') = (failure_code IS NOT NULL)),
    CONSTRAINT ck_claim_submission_rejected CHECK ((status = 'REJECTED') = (rejection_reason IS NOT NULL)),
    CONSTRAINT ck_claim_submission_assessed CHECK (
        status IN ('OCR_PENDING','ASSESSING','FAILED')
        OR (assessment IS NOT NULL AND assessment_id IS NOT NULL AND behavior_status IS NOT NULL)),
    CONSTRAINT ck_claim_submission_due CHECK ((status IN ('OCR_PENDING','ASSESSING')) = (next_attempt_at IS NOT NULL)),
    CONSTRAINT ck_claim_submission_lease CHECK ((lease_token IS NULL) = (lease_until IS NULL)),
    CONSTRAINT ck_claim_submission_decided CHECK ((status IN ('APPROVED','REJECTED')) = (decided_at IS NOT NULL)),
    CONSTRAINT ck_claim_submission_review_key CHECK (
        (review_client_id IS NULL) = (review_idempotency_key IS NULL)
        AND (review_client_id IS NULL) = (review_request_hash IS NULL))
);

-- Job nhận việc: hồ sơ đến hạn, cũ nhất trước (FOR UPDATE SKIP LOCKED). Index một phần: hồ sơ đã xong không nằm trong.
CREATE INDEX ix_claim_submission_due ON policy.claim_submission (next_attempt_at)
    WHERE status IN ('OCR_PENDING','ASSESSING');

-- Lịch sử chỉ thêm, mỗi lần đổi trạng thái một dòng (như policy_status_history).
CREATE TABLE policy.claim_submission_history (
    id             BIGINT        GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    submission_id  UUID          NOT NULL REFERENCES policy.claim_submission(id),
    from_status    VARCHAR(20),
    to_status      VARCHAR(20)   NOT NULL,
    reason         VARCHAR(500),                                  -- mã lỗi, lý do từ chối, ghi chú người duyệt
    amount         NUMERIC(19,2),                                 -- số người duyệt chốt (nếu có)
    currency       CHAR(3),
    changed_by     VARCHAR(64)   NOT NULL,                        -- sub hoặc 'system:claim-submission'
    changed_at     TIMESTAMPTZ   NOT NULL DEFAULT now(),
    CONSTRAINT ck_claim_submission_history_amount CHECK ((amount IS NULL) = (currency IS NULL))
);
CREATE INDEX ix_claim_submission_history ON policy.claim_submission_history (submission_id, changed_at);
