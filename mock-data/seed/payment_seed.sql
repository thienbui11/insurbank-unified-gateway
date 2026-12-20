-- =====================================================================
-- Seed payment_db (LOCAL/DEMO). Chạy SAU khi Payment Service đã migrate Flyway V1-V10
-- (profile local, có db/migration-local: V5, V9, V10). Dữ liệu hư cấu.
-- Gồm: tài khoản + sổ cái ngân hàng giả lập (lịch sử 3 tháng cho cross-sell và ca H5),
--      các payment đã thu khớp với premium_schedule PAID bên policy_seed.sql.
-- Bất biến kiểm tra được: account.balance = balance_after của bút toán cuối cùng.
-- =====================================================================
BEGIN;

INSERT INTO mock_core_bank.account (id, customer_ref, account_ref, currency, balance, status) VALUES
    -- H1: tài khoản lương, đủ tiền -> dùng cho demo "50 luồng trừ tiền song song"
    ('0193f000-0000-7000-8000-000000000501', 'CUS-00187', 'ACCTKN-00187-01', 'VND', 52632000, 'ACTIVE'),
    -- H5: tài khoản mới mở 15/09, hiện còn 50.000 -> kỳ sau sẽ INSUFFICIENT_FUNDS
    ('0193f000-0000-7000-8000-000000000502', 'CUS-00932', 'ACCTKN-00932-01', 'VND', 50000, 'ACTIVE'),
    -- Tài khoản bị phong tỏa -> demo ACCOUNT_BLOCKED
    ('0193f000-0000-7000-8000-000000000503', 'CUS-00415', 'ACCTKN-00415-01', 'VND', 30000000, 'FROZEN'),
    ('0193f000-0000-7000-8000-000000000504', 'CUS-00051', 'ACCTKN-00051-01', 'VND', 75000000, 'ACTIVE')
ON CONFLICT (id) DO NOTHING;

-- Ngày mở tài khoản (V10 local): đặc trưng accountAgeDays cho thẩm định bồi thường (Tuần 10).
-- UPDATE riêng để chạy lại seed trên DB đã seed trước V10 cũng điền được; chỉ điền ô còn trống.
UPDATE mock_core_bank.account a SET opened_on = v.opened_on::date
FROM (VALUES
    ('ACCTKN-00187-01', '2019-03-12'),   -- H1: tài khoản lương nhiều năm
    ('ACCTKN-00932-01', '2026-09-15'),   -- H5: mở 5 ngày trước khi đóng phí kỳ đầu
    ('ACCTKN-00415-01', '2021-06-01'),
    ('ACCTKN-00051-01', '2018-11-20')
) AS v(account_ref, opened_on)
WHERE a.account_ref = v.account_ref AND a.opened_on IS NULL;

-- ---------------------------------------------------------------------
-- Sổ cái H1 (CUS-00187): số dư đầu kỳ 01/09 = 18.000.000.
-- Hồ sơ chi tiêu: lương đều, xăng, giáo dục con, du lịch, y tế -> persona cross-sell
-- "gia đình trẻ, đi lại nhiều" (gợi ý bảo hiểm du lịch + sức khỏe cho con).
-- ---------------------------------------------------------------------
INSERT INTO mock_core_bank.ledger_entry
    (account_id, direction, amount, balance_after, category, merchant_name, external_ref, booked_at)
SELECT v.account_id::uuid, v.direction, v.amount, v.balance_after, v.category, v.merchant_name, v.external_ref::uuid, v.booked_at::timestamptz
FROM (VALUES
    ('0193f000-0000-7000-8000-000000000501', 'C', 32000000, 50000000, 'SALARY',    'CONG TY ABC - LUONG T8',      NULL, '2026-09-05 10:00:00+07'),
    ('0193f000-0000-7000-8000-000000000501', 'D',  1200000, 48800000, 'FUEL',      'PETROLIMEX CH 12',            NULL, '2026-09-08 18:20:00+07'),
    ('0193f000-0000-7000-8000-000000000501', 'D',   500000, 48300000, 'PREMIUM',   'PHI BAO HIEM SK-2026-000187', '0193f000-0000-7000-8000-000000000301', '2026-09-15 08:00:05+07'),
    ('0193f000-0000-7000-8000-000000000501', 'D',  8500000, 39800000, 'EDUCATION', 'TRUONG MAM NON HOA SEN',      NULL, '2026-09-20 09:30:00+07'),
    ('0193f000-0000-7000-8000-000000000501', 'C', 32000000, 71800000, 'SALARY',    'CONG TY ABC - LUONG T9',      NULL, '2026-10-05 10:00:00+07'),
    ('0193f000-0000-7000-8000-000000000501', 'D', 21838000, 49962000, 'HOSPITAL',  'BV DA KHOA AN PHUC',          NULL, '2026-10-05 15:40:00+07'),
    ('0193f000-0000-7000-8000-000000000501', 'D',  1350000, 48612000, 'FUEL',      'PETROLIMEX CH 12',            NULL, '2026-10-12 19:05:00+07'),
    ('0193f000-0000-7000-8000-000000000501', 'D',   500000, 48112000, 'PREMIUM',   'PHI BAO HIEM SK-2026-000187', '0193f000-0000-7000-8000-000000000302', '2026-10-15 08:00:04+07'),
    ('0193f000-0000-7000-8000-000000000501', 'D', 14200000, 33912000, 'TRAVEL',    'VIETNAM AIRLINES',            NULL, '2026-10-26 21:10:00+07'),
    ('0193f000-0000-7000-8000-000000000501', 'C', 32000000, 65912000, 'SALARY',    'CONG TY ABC - LUONG T10',     NULL, '2026-11-05 10:00:00+07'),
    ('0193f000-0000-7000-8000-000000000501', 'D',  1280000, 64632000, 'FUEL',      'PETROLIMEX CH 12',            NULL, '2026-11-09 07:45:00+07'),
    ('0193f000-0000-7000-8000-000000000501', 'D',  9600000, 55032000, 'TRAVEL',    'AGODA',                       NULL, '2026-11-11 22:15:00+07'),
    ('0193f000-0000-7000-8000-000000000501', 'D',  2400000, 52632000, 'HOSPITAL',  'PHONG KHAM NHI DONG',         NULL, '2026-11-13 16:30:00+07')
) AS v(account_id, direction, amount, balance_after, category, merchant_name, external_ref, booked_at)
WHERE NOT EXISTS (SELECT 1 FROM mock_core_bank.ledger_entry e
                  WHERE e.account_id = '0193f000-0000-7000-8000-000000000501');

-- ---------------------------------------------------------------------
-- Sổ cái H5 (CUS-00932): tài khoản mở 15/09 số dư 0. Khớp transactions/H5_transactions_3m.json.
-- Tín hiệu BEHAVIOR_ANOMALY: không có lương, tiền vào từ 2 cá nhân rồi đóng phí ngay.
-- ---------------------------------------------------------------------
INSERT INTO mock_core_bank.ledger_entry
    (account_id, direction, amount, balance_after, category, merchant_name, external_ref, booked_at)
SELECT v.account_id::uuid, v.direction, v.amount, v.balance_after, v.category, v.merchant_name, v.external_ref::uuid, v.booked_at::timestamptz
FROM (VALUES
    ('0193f000-0000-7000-8000-000000000502', 'C', 15000000, 15000000, 'TRANSFER_IN', 'CA NHAN - LE THI H.',         NULL, '2026-09-18 11:02:00+07'),
    ('0193f000-0000-7000-8000-000000000502', 'C', 20000000, 35000000, 'TRANSFER_IN', 'CA NHAN - PHAM VAN K.',       NULL, '2026-09-18 11:47:00+07'),
    ('0193f000-0000-7000-8000-000000000502', 'D', 34800000,   200000, 'PREMIUM',     'PHI BAO HIEM SK-2026-000951', '0193f000-0000-7000-8000-000000000303', '2026-09-20 09:15:12+07'),
    ('0193f000-0000-7000-8000-000000000502', 'D',   150000,    50000, 'FEE',         'PHI DICH VU',                 NULL, '2026-10-02 08:00:00+07')
) AS v(account_id, direction, amount, balance_after, category, merchant_name, external_ref, booked_at)
WHERE NOT EXISTS (SELECT 1 FROM mock_core_bank.ledger_entry e
                  WHERE e.account_id = '0193f000-0000-7000-8000-000000000502');

-- Yêu cầu trừ tiền phía ngân hàng (idempotent theo external_ref = payment.id)
INSERT INTO mock_core_bank.debit_request (external_ref, account_id, amount, result, bank_reference, created_at) VALUES
    ('0193f000-0000-7000-8000-000000000301', '0193f000-0000-7000-8000-000000000501',   500000, 'SUCCEEDED', 'MCB260915000187', '2026-09-15 08:00:03+07'),
    ('0193f000-0000-7000-8000-000000000302', '0193f000-0000-7000-8000-000000000501',   500000, 'SUCCEEDED', 'MCB261015000187', '2026-10-15 08:00:02+07'),
    ('0193f000-0000-7000-8000-000000000303', '0193f000-0000-7000-8000-000000000502', 34800000, 'SUCCEEDED', 'MCB260920000951', '2026-09-20 09:15:10+07')
ON CONFLICT (external_ref) DO NOTHING;

-- Payment đã thu, khớp premium_schedule PAID bên policy_db
INSERT INTO payment.payment
    (id, policy_id, premium_schedule_id, installment_no, customer_ref, debit_account_ref,
     amount, currency, channel, status, bank_reference, idempotency_key,
     created_at, updated_at, completed_at)
VALUES
    ('0193f000-0000-7000-8000-000000000301', '0193f000-0000-7000-8000-000000000101', '0193f000-0000-7000-8000-000000000401', 7,
     'CUS-00187', 'ACCTKN-00187-01', 500000, 'VND', 'AUTO_DEBIT', 'SUCCEEDED', 'MCB260915000187',
     'autodebit:0193f000-0000-7000-8000-000000000401:1',
     '2026-09-15 08:00:01+07', '2026-09-15 08:00:05+07', '2026-09-15 08:00:05+07'),
    ('0193f000-0000-7000-8000-000000000302', '0193f000-0000-7000-8000-000000000101', '0193f000-0000-7000-8000-000000000402', 8,
     'CUS-00187', 'ACCTKN-00187-01', 500000, 'VND', 'AUTO_DEBIT', 'SUCCEEDED', 'MCB261015000187',
     'autodebit:0193f000-0000-7000-8000-000000000402:1',
     '2026-10-15 08:00:01+07', '2026-10-15 08:00:04+07', '2026-10-15 08:00:04+07'),
    ('0193f000-0000-7000-8000-000000000303', '0193f000-0000-7000-8000-000000000105', '0193f000-0000-7000-8000-000000000405', 1,
     'CUS-00932', 'ACCTKN-00932-01', 34800000, 'VND', 'AUTO_DEBIT', 'SUCCEEDED', 'MCB260920000951',
     'autodebit:0193f000-0000-7000-8000-000000000405:1',
     '2026-09-20 09:15:08+07', '2026-09-20 09:15:12+07', '2026-09-20 09:15:12+07')
ON CONFLICT (id) DO NOTHING;

COMMIT;
