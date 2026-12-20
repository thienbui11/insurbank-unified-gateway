-- =====================================================================
-- Seed policy_db (LOCAL/DEMO). Chạy SAU khi Policy Service đã migrate Flyway V1-V6.
-- Dữ liệu hư cấu. Ngày demo cố định: 2026-11-15.
-- Idempotent: chạy lại không lỗi (ON CONFLICT DO NOTHING).
-- =====================================================================
BEGIN;

INSERT INTO policy.product (code, name, line_of_business) VALUES
    ('HEALTH_GOLD', 'An Tâm Sức Khỏe (SK-2026.1)', 'HEALTH'),
    ('MOTOR_BASIC', 'An Tâm Xe (XE-2026.1)',       'MOTOR')
ON CONFLICT (code) DO NOTHING;

-- Bộ điều khoản AI dùng để thẩm định (V6, productVersion của POST /v1/claims/assess). V6 cũng UPDATE hai dòng này,
-- nhưng chỉ có tác dụng khi seed chạy trước V6; seed chạy sau thì cần dòng dưới.
UPDATE policy.product SET rules_version = 'SK-2026.1' WHERE code = 'HEALTH_GOLD' AND rules_version IS NULL;
UPDATE policy.product SET rules_version = 'XE-2026.1' WHERE code = 'MOTOR_BASIC' AND rules_version IS NULL;

-- 12 hợp đồng ứng với 12 ca trong mock-data/claims/golden_cases.json
INSERT INTO policy.policy
    (id, policy_number, product_code, customer_ref, debit_account_ref, status,
     sum_insured, premium_amount, currency, payment_frequency, grace_period_days,
     effective_date, expiry_date)
VALUES
    -- H1: Nguyễn Minh Anh, đóng phí tháng, có kỳ đến hạn để demo auto-debit
    ('0193f000-0000-7000-8000-000000000101', 'SK-2026-000187', 'HEALTH_GOLD', 'CUS-00187', 'ACCTKN-00187-01', 'ACTIVE',
     200000000, 500000,   'VND', 'MONTHLY', 30, '2026-03-01', '2027-03-01'),
    ('0193f000-0000-7000-8000-000000000102', 'SK-2026-000214', 'HEALTH_GOLD', 'CUS-00214', 'ACCTKN-00214-01', 'ACTIVE',
     200000000, 6000000,  'VND', 'ANNUAL',  30, '2026-02-10', '2027-02-10'),
    ('0193f000-0000-7000-8000-000000000103', 'SK-2026-000233', 'HEALTH_GOLD', 'CUS-00233', 'ACCTKN-00233-01', 'ACTIVE',
     200000000, 6000000,  'VND', 'ANNUAL',  30, '2026-01-20', '2027-01-20'),
    ('0193f000-0000-7000-8000-000000000104', 'SK-2026-000376', 'HEALTH_GOLD', 'CUS-00376', 'ACCTKN-00376-01', 'ACTIVE',
     200000000, 6000000,  'VND', 'ANNUAL',  30, '2026-04-01', '2027-04-01'),
    -- H5: Trần Văn Bình, gói cao cấp đóng một lần 34.800.000, hiệu lực 20/09, tài khoản mở 15/09
    ('0193f000-0000-7000-8000-000000000105', 'SK-2026-000951', 'HEALTH_GOLD', 'CUS-00932', 'ACCTKN-00932-01', 'ACTIVE',
     1000000000, 34800000, 'VND', 'ANNUAL', 30, '2026-09-20', '2027-09-20'),
    ('0193f000-0000-7000-8000-000000000106', 'SK-2026-000402', 'HEALTH_GOLD', 'CUS-00402', 'ACCTKN-00402-01', 'ACTIVE',
     200000000, 6000000,  'VND', 'ANNUAL',  30, '2026-05-01', '2027-05-01'),
    -- E2: đã dùng 92/100 triệu hạn mức nội trú năm 2026 (xem policy.claim_limit bên dưới)
    ('0193f000-0000-7000-8000-000000000107', 'SK-2026-000415', 'HEALTH_GOLD', 'CUS-00415', 'ACCTKN-00415-01', 'ACTIVE',
     200000000, 6000000,  'VND', 'ANNUAL',  30, '2026-01-05', '2027-01-05'),
    ('0193f000-0000-7000-8000-000000000108', 'SK-2026-000488', 'HEALTH_GOLD', 'CUS-00488', 'ACCTKN-00488-01', 'ACTIVE',
     200000000, 6000000,  'VND', 'ANNUAL',  30, '2026-06-15', '2027-06-15'),
    ('0193f000-0000-7000-8000-000000000201', 'XE-2026-000051', 'MOTOR_BASIC', 'CUS-00051', 'ACCTKN-00051-01', 'ACTIVE',
     550000000, 8200000,  'VND', 'ANNUAL',  30, '2026-02-01', '2027-02-01'),
    -- M2: mua 22:40 ngày 01/11, báo tai nạn 02/11
    ('0193f000-0000-7000-8000-000000000202', 'XE-2026-000077', 'MOTOR_BASIC', 'CUS-00077', 'ACCTKN-00077-01', 'ACTIVE',
     480000000, 7600000,  'VND', 'ANNUAL',  30, '2026-11-01', '2027-11-01'),
    ('0193f000-0000-7000-8000-000000000203', 'XE-2026-000093', 'MOTOR_BASIC', 'CUS-00093', 'ACCTKN-00093-01', 'ACTIVE',
     550000000, 8200000,  'VND', 'ANNUAL',  30, '2026-03-12', '2027-03-12'),
    ('0193f000-0000-7000-8000-000000000204', 'XE-2026-000118', 'MOTOR_BASIC', 'CUS-00118', 'ACCTKN-00118-01', 'ACTIVE',
     420000000, 6900000,  'VND', 'ANNUAL',  30, '2026-07-08', '2027-07-08')
ON CONFLICT (id) DO NOTHING;

-- Lịch kỳ phí. last_payment_id trỏ sang payment.payment trong payment_seed.sql (không FK chéo).
INSERT INTO policy.premium_schedule
    (id, policy_id, installment_no, due_date, amount, currency, status,
     collect_attempts, next_attempt_at, last_payment_id, paid_at)
VALUES
    -- H1: kỳ 7, 8 đã thu; kỳ 9 đến hạn ngày demo -> DuePremiumJob sẽ phát PremiumDue; kỳ 10 tháng sau
    ('0193f000-0000-7000-8000-000000000401', '0193f000-0000-7000-8000-000000000101', 7,  '2026-09-15', 500000, 'VND', 'PAID',
     1, NULL, '0193f000-0000-7000-8000-000000000301', '2026-09-15 08:00:05+07'),
    ('0193f000-0000-7000-8000-000000000402', '0193f000-0000-7000-8000-000000000101', 8,  '2026-10-15', 500000, 'VND', 'PAID',
     1, NULL, '0193f000-0000-7000-8000-000000000302', '2026-10-15 08:00:04+07'),
    ('0193f000-0000-7000-8000-000000000403', '0193f000-0000-7000-8000-000000000101', 9,  '2026-11-15', 500000, 'VND', 'SCHEDULED',
     0, '2026-11-15 08:00:00+07', NULL, NULL),
    ('0193f000-0000-7000-8000-000000000404', '0193f000-0000-7000-8000-000000000101', 10, '2026-12-15', 500000, 'VND', 'SCHEDULED',
     0, '2026-12-15 08:00:00+07', NULL, NULL),
    -- H5: phí năm đã thu bằng auto-debit ngày 20/09
    ('0193f000-0000-7000-8000-000000000405', '0193f000-0000-7000-8000-000000000105', 1,  '2026-09-20', 34800000, 'VND', 'PAID',
     1, NULL, '0193f000-0000-7000-8000-000000000303', '2026-09-20 09:15:12+07')
ON CONFLICT (id) DO NOTHING;

-- Hạn mức năm theo quyền lợi (V5). Khớp bảng quyền lợi bên AI Service (benefits.py): SK-4.1 nội trú 100 triệu/năm,
-- SK-4.3 ngoại trú chỉ có trần theo lần (AI áp), xe theo số tiền bảo hiểm của hợp đồng.
INSERT INTO policy.product_benefit_limit (product_code, benefit, limit_basis, annual_limit, currency) VALUES
    ('HEALTH_GOLD', 'INPATIENT',  'FIXED',       100000000, 'VND'),
    ('HEALTH_GOLD', 'OUTPATIENT', 'NONE',        NULL,      'VND'),
    ('MOTOR_BASIC', 'MOTOR',      'SUM_INSURED', NULL,      'VND')
ON CONFLICT (product_code, benefit) DO NOTHING;

-- E2: năm hợp đồng 05/01/2026 - 05/01/2027 đã dùng 92.000.000 nội trú; claim 15 triệu chỉ được 8 triệu (PARTIAL)
INSERT INTO policy.claim_limit
    (policy_id, benefit, period_start, period_end, limit_amount, used_amount, currency)
VALUES
    ('0193f000-0000-7000-8000-000000000107', 'INPATIENT', '2026-01-05', '2027-01-05', 100000000, 92000000, 'VND')
ON CONFLICT (policy_id, benefit, period_start) DO NOTHING;

INSERT INTO policy.policy_status_history (policy_id, from_status, to_status, reason, changed_by, changed_at)
SELECT v.policy_id::uuid, v.from_status, v.to_status, v.reason, v.changed_by, v.changed_at::timestamptz
FROM (VALUES
    ('0193f000-0000-7000-8000-000000000101', 'PENDING_ISSUE', 'ACTIVE', 'Phát hành hợp đồng', 'seed', '2026-03-01 09:00:00+07'),
    ('0193f000-0000-7000-8000-000000000105', 'PENDING_ISSUE', 'ACTIVE', 'Phát hành sau khi thu phí năm', 'system:payment-result', '2026-09-20 09:15:13+07')
) AS v(policy_id, from_status, to_status, reason, changed_by, changed_at)
WHERE NOT EXISTS (SELECT 1 FROM policy.policy_status_history h WHERE h.policy_id = v.policy_id::uuid);

COMMIT;
