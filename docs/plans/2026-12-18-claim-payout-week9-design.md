# Tuần 9: duyệt bồi thường có trừ hạn mức (Policy) và chi tiền idempotent (Payment)

- **Ngày:** 18/12/2026
- **Trạng thái:** Thien duyệt toàn bộ ngày 18/12/2026, kể cả các mục *Claude chọn*. 9a (Policy) đã merge (PR #33); 9b (Payment) đã merge (PR #34); 9c (đối soát lệnh chi, e2e) đã hiện thực.
- **Đầu vào:**
  - [thiết kế tuần 7](2026-12-15-claim-assessment-design.md), mục 2: tuần 9 = Policy (claim, hạn mức, duyệt có khóa, outbox `ClaimApproved`, test đồng thời E2) và Payment (consume `ClaimApproved`, chi tiền idempotent);
  - [`ClaimApproved.avsc`](../../contracts/events/ClaimApproved.avsc), [ADR-0005](../adr/0005-transactional-outbox-inbox.md), [0006](../adr/0006-idempotency-and-locking.md), [0007](../adr/0007-auto-debit-two-short-transactions.md), [0011](../adr/0011-kafka-error-handling-and-relay.md), [0012](../adr/0012-payment-reconciliation.md);
  - ca E2 trong [`claim-mock-data.md`](../claim-mock-data.md).

## 1. Ý chính

AI đã trả đề xuất (`decision`, `approvedAmount`, `citedClauses`, `fraud`). Tuần 9 làm phần **Java quyết định tiền**:

1. **Policy** nhận yêu cầu duyệt một claim. Trong **một transaction**, có khóa theo `policyId`:
   - tính `approvedAmount = min(đề xuất AI, hạn mức còn lại)`;
   - trừ hạn mức;
   - lưu claim;
   - ghi outbox `ClaimApproved`.
2. **Payment** nhận `ClaimApproved` và chi tiền vào tài khoản khách theo khuôn auto-debit: TX1 → ngân hàng → TX2, timeout thành `UNKNOWN`, không tự gửi lại lệnh. Mỗi `claimId` chỉ chi một lần (`claim:{claimId}`).

Bất biến cần chứng minh bằng test:

- **E2:** hai claim cùng hợp đồng duyệt đồng thời không bao giờ làm tổng đã dùng vượt hạn mức.
- **Chi trùng:** một `ClaimApproved` giao lặp hay giao đồng thời 10 lần thì đúng một lệnh ghi có ở ngân hàng.

## 2. Chia việc (*Claude chọn*)

| PR | Nội dung | Kiểm chứng chính |
| --- | --- | --- |
| 9a `feat/policy-claim-approval` | Policy: `V5` (hạn mức theo hợp đồng và năm hợp đồng, bảng claim); domain `Claim`, `ClaimLimit`; use case duyệt; `POST /v1/claims/{claimId}/approval`; outbox `ClaimApproved`; OpenAPI `policy.yaml` | Unit; IT 50 luồng × 2 claim (E2); IT relay `ClaimApproved` ra Kafka đúng Avro |
| 9b `feat/payment-claim-disbursement` | Payment: `V8` bảng `disbursement`; ngân hàng giả lập thêm lệnh ghi có (`V9` local); consumer `ClaimApproved`; use case chi tiền TX1/TX2; `UNKNOWN` | Unit; IT giao lặp đồng thời; IT mất phản hồi → `UNKNOWN` |
| 9c `feat/payment-disbursement-reconciliation` | Job đối soát mở rộng cho lệnh chi `UNKNOWN`/treo (cùng khuôn ADR-0012); kịch bản e2e duyệt → chi trong `tests/e2e` | IT đối soát; `make e2e` |

## 3. Policy: dữ liệu (`V5`)

### 3.1 Hạn mức (*Claude chọn*)

Hạn mức tính theo **quyền lợi** và **năm hợp đồng**. Năm hợp đồng là các mốc kỷ niệm của `effective_date`, chọn theo ngày sự kiện của claim.

| Sản phẩm | Quyền lợi | Hạn mức năm | Nguồn |
| --- | --- | --- | --- |
| `HEALTH_GOLD` (SK-2026.1) | `INPATIENT` | 100.000.000 | SK-4.1 |
| `HEALTH_GOLD` | `OUTPATIENT` | không có hạn mức năm (trần theo lần 1.500.000 do AI áp) | SK-4.3 |
| `MOTOR_BASIC` (XE-2026.1) | `MOTOR` | `policy.sum_insured` | hợp đồng |

Hạn mức năm theo sản phẩm nằm ở bảng tham chiếu `policy.product_benefit_limit`, nạp bằng seed như bảng `product`. Đây là bản sao có chủ ý của bảng quyền lợi bên AI: Java và Python không chia sẻ code. Quyền lợi cần hạn mức mà thiếu cấu hình thì **từ chối duyệt** (422), không coi là không giới hạn.

```text
policy.product_benefit_limit (product_code FK, benefit, annual_limit NUMERIC(19,2) NULL)
    PK (product_code, benefit); NULL = theo policy.sum_insured
policy.claim_limit (policy_id FK, benefit, period_start DATE, period_end DATE,
                    limit_amount NUMERIC(19,2), used_amount NUMERIC(19,2), version, updated_at)
    PK (policy_id, benefit, period_start)
    CHECK (0 <= used_amount AND used_amount <= limit_amount), CHECK (period_end > period_start)
```

- Dòng `claim_limit` sinh lười ở claim đầu tiên của năm đó (`INSERT ... ON CONFLICT DO NOTHING`). `limit_amount` được chụp lại lúc tạo, nên đổi bảng sản phẩm không đổi năm đang chạy.
- Seed thêm dòng đã dùng 92.000.000 cho hợp đồng của ca E2.

### 3.2 Claim

```text
policy.claim (
    id UUID PK (UUIDv7),
    claim_id VARCHAR(40) UNIQUE,                 -- mã nghiệp vụ, VD CLM-2026-1102
    policy_id FK, benefit, event_date DATE,
    client_id VARCHAR(255), idempotency_key VARCHAR(128), request_hash CHAR(64),
    status VARCHAR(20) CHECK IN ('APPROVED','REJECTED'),
    decision VARCHAR(20) CHECK IN ('APPROVE','PARTIAL','REJECT'),
    rejection_reason VARCHAR(40),                -- VD LIMIT_EXHAUSTED
    claimed_amount, proposed_amount, approved_amount NUMERIC(19,2), currency CHAR(3),
    cited_clauses TEXT[], fraud_score SMALLINT, assessment_id UUID NULL,
    approved_by VARCHAR(64), decided_at TIMESTAMPTZ, created_at TIMESTAMPTZ
)
UNIQUE (client_id, idempotency_key)
CHECK (0 <= approved_amount AND approved_amount <= proposed_amount AND proposed_amount <= claimed_amount)
CHECK ((status = 'APPROVED') = (approved_amount > 0))
CHECK (fraud_score BETWEEN 0 AND 59)              -- hồ sơ SIU (>= 60) không bao giờ được chi
```

Claim mới mang tên `claim` trong Policy vì Policy là nơi giữ hạn mức. Bên AI, `claim_assessments` là báo cáo đề xuất; hai bên nối nhau bằng `assessment_id` logic, không có FK.

## 4. Policy: duyệt claim

### 4.1 API

`POST /v1/claims/{claimId}/approval`, bắt buộc header `Idempotency-Key`. Body là đề xuất của AI cộng dữ kiện:

| Trường | Ghi chú |
| --- | --- |
| `policyId` (UUID), `benefit`, `eventDate` | `benefit` thuộc `INPATIENT`, `OUTPATIENT`, `MOTOR`, phải khớp nghiệp vụ của sản phẩm |
| `claimedAmount`, `proposedAmount` | Chuỗi thập phân như các API khác. `proposedAmount` = `approvedAmount` của báo cáo AI |
| `aiDecision` | Chỉ nhận `APPROVE` hoặc `PARTIAL`; `MANUAL_REVIEW`, `SIU_REFERRAL`, `REJECT` thì 422 |
| `citedClauses`, `fraudScore`, `assessmentId` | Ghi vào claim và vào sự kiện để truy vết |

Phản hồi 201 có `status`, `approvedAmount` cuối cùng, `decision`, `remainingLimit`. Từ chối vì hết hạn mức vẫn là 201 với `status = REJECTED`: đó là một quyết định đã ghi, không phải lỗi request.

### 4.2 Ai được duyệt (*Claude chọn*)

`approvedBy` lấy từ JWT (`sub`), không từ body. Có hai quyền:

- **`claims:approve:auto`** (tài khoản dịch vụ của Claim API ở tuần 10): chỉ khi `fraudScore < 30`. `approved_by = system:auto`, đúng mô tả trong `ClaimApproved.avsc`.
- **`claims:approve`** (người duyệt): khi `fraudScore < 60`. Đây là đường cho hồ sơ AI xếp `MANUAL_REVIEW`: người duyệt đọc báo cáo rồi gửi lại với `aiDecision` `APPROVE`/`PARTIAL`.
- `fraudScore >= 60` thì không quyền nào duyệt được (khớp CHECK ở DB).

Ngưỡng tự duyệt theo số tiền (D3, báo cáo đề xuất 10.000.000) **chưa áp**, giữ mặc định đến khi Thien chốt.

### 4.3 Transaction (một transaction, `READ COMMITTED`)

1. Tìm claim theo `(client_id, idempotency_key)`:
   - cùng `request_hash` thì trả lại kết quả đã lưu (`Idempotent-Replayed: true`);
   - khác hash thì 422 `IDEMPOTENCY_KEY_REUSED`.
2. **`SELECT ... FOR UPDATE` dòng `policy`.** Đây là "khóa theo `policyId`", cùng thứ tự khóa với consumer kết quả thu phí (`policy` trước). Mọi claim của một hợp đồng xếp hàng tại đây.
3. Kiểm hợp đồng: trạng thái `ACTIVE` hoặc `GRACE`, `eventDate` trong `[effective_date, expiry_date)`. Sai thì 422.
4. `claim_id` đã có (khóa idempotency khác) thì 409 `CLAIM_ALREADY_DECIDED`, kèm kết quả cũ.
5. Lấy hoặc tạo dòng `claim_limit` của năm hợp đồng chứa `eventDate`. Đã giữ khóa `policy` nên không cần khóa thêm.
6. `approved = min(proposed, limit - used)`:
   - `approved = 0`: claim `REJECTED`, lý do `LIMIT_EXHAUSTED`, không có sự kiện;
   - `0 < approved < proposed`: `decision = PARTIAL`;
   - còn lại: giữ `decision` của AI.
7. `UPDATE claim_limit SET used_amount = used_amount + :approved`. CHECK `used <= limit` là lưới an toàn cuối.
8. `INSERT claim`, rồi `INSERT outbox_event` `ClaimApproved` nếu `APPROVED`.
   - `payoutAccountRef = policy.debit_account_ref` (*Claude chọn*): Bancassurance chi về đúng tài khoản ngân hàng đã ủy quyền trích phí. Tài khoản nhận riêng để sau.
   - `occurredAt`, `approvedAt` lấy từ `Clock`.

Không gọi hệ thống ngoài nào trong transaction (bất biến 4): Policy không gọi AI. Đề xuất AI do bên gọi mang tới.

**Vì sao khóa dòng `policy` mà không dùng Redis hay optimistic lock trên `claim_limit`:**

- Đúng đắn phải nằm ở DB.
- Số claim của một hợp đồng ít nên tranh chấp thấp, xếp hàng ngắn.
- Optimistic lock sẽ làm claim thứ hai thất bại rồi phải retry ở bên gọi.
- Policy chưa có Redis, và thêm Redis chỉ giảm tranh chấp chứ không thêm đúng đắn (ADR-0006).

### 4.4 Test 9a

- **Unit:** tính `approved`, chọn năm hợp đồng (ngày 29/2, ngày đúng kỷ niệm), máy trạng thái claim, quyền theo `fraudScore`, mapping lỗi.
- **IT E2:** hợp đồng còn 8.000.000. 50 luồng gửi đồng thời hai claim 15.000.000 và 6.000.000, mỗi claim nhiều lần với cùng khóa idempotency. Kỳ vọng:
  - đúng hai dòng `claim`;
  - tổng duyệt bằng 8.000.000, `used_amount` bằng 100.000.000;
  - claim sau được phần còn lại hoặc `REJECTED`;
  - số `ClaimApproved` bằng số claim `APPROVED`.
- **IT idempotency:** cùng khóa cùng body trả lại kết quả cũ; cùng khóa khác body thì 422; khác khóa cùng `claimId` thì 409.
- **IT Kafka:** relay `ClaimApproved` theo Avro hợp đồng, key `policyId`, header `event_id`.

## 5. Payment: chi tiền (`V8`, 9b)

```text
payment.disbursement (
    id UUID PK (UUIDv7, = external_ref gửi ngân hàng),
    claim_id VARCHAR(40), idempotency_key VARCHAR(80) UNIQUE,   -- 'claim:' || claim_id
    policy_id UUID, source_event_id UUID,
    payout_account_ref VARCHAR(64), amount NUMERIC(19,2) CHECK (> 0), currency CHAR(3),
    status VARCHAR(20) CHECK IN ('PENDING','PROCESSING','SUCCEEDED','FAILED','UNKNOWN'),
    bank_reference VARCHAR(64), failure_code VARCHAR(40),
    version BIGINT, created_at, updated_at, completed_at
)
CHECK ((status = 'SUCCEEDED') = (bank_reference IS NOT NULL))
+ payment.disbursement_status_history (append-only, như payment)
```

- **Ngân hàng giả lập (`V9`, `db/migration-local`):**
  - bảng `credit_request`, idempotent theo `external_ref`;
  - cộng số dư và ghi `ledger_entry` direction `C`, category `CLAIM_PAYOUT`;
  - tài khoản `FROZEN` hoặc `CLOSED` thì từ chối.
- **`CoreBankPort`:** thêm `credit(CreditInstruction)` và `inquireCredit(externalRef)`, tách khỏi `debit` để không lệnh nào bị gửi nhầm chiều.
- **Luồng** `ClaimApprovedConsumer` → `ExecuteDisbursementService`:
  1. **TX1:** inbox (`processed_event`), rồi `INSERT disbursement`.
     - Trùng `uq_disbursement_idempotency` nghĩa là claim đã có lệnh chi: lấy lệnh hiện có. Nếu đã chốt thì dừng; nếu còn `PENDING` thì tiếp tục, vì ngân hàng idempotent theo `external_ref`.
     - Sau đó chuyển `PENDING` → `PROCESSING`.
  2. Gọi `credit` ngoài transaction.
  3. **TX2:** `SUCCEEDED` (có `bank_reference`) hoặc `FAILED` (`ACCOUNT_BLOCKED`...) hoặc `UNKNOWN` (timeout). `UNKNOWN` thì không tự gửi lại; 9c đối soát.
- **Không dùng Redis lock** (*Claude chọn*): ghi có không có dòng nóng như số dư trích nợ.
  - Ba lớp chống chi trùng: inbox theo `eventId`; unique `claim:{claimId}`; ngân hàng idempotent theo `external_ref`.
  - Như vậy vẫn đủ ba lớp của ADR-0006, với lớp ngân hàng thay cho lớp Redis.
- **Không phát sự kiện kết quả** ở tuần 9: hợp đồng sự kiện chưa có `ClaimPaid`. Cần thì thêm `.avsc` mới (BACKWARD) cùng producer và consumer trong một PR sau.
- **Test 9b:**
  - unit máy trạng thái;
  - IT 10 lần giao đồng thời cùng sự kiện: đúng một `credit_request`, số dư tăng đúng một lần;
  - IT mất phản hồi: lệnh thành `UNKNOWN`, không có lệnh thứ hai;
  - IT tài khoản khóa: `FAILED`.

## 6. Đối soát và e2e (9c)

- **Đối soát:** job ADR-0012 thêm nhánh cho `disbursement` `UNKNOWN` hoặc treo `PROCESSING`. Job chỉ gọi `inquireCredit`, không bao giờ `credit`; quá hạn lệnh cộng thời gian ân hạn thì `FAILED` (`BANK_NOT_RECEIVED`).
- **e2e** (`tests/e2e`, jar thật):
  - duyệt claim H1 → `ClaimApproved` → Payment chi → số dư tài khoản tăng đúng một lần;
  - E2 hai claim đồng thời qua HTTP thật.

## 7. Ràng buộc chung

- Tiền `NUMERIC(19,2)` / `BigDecimal` (`compareTo`), UUIDv7 qua `IdGenerator`, `Clock` inject.
- Migration Policy tiếp theo `V5`; Payment `V8` (production) và `V9` (`db/migration-local`).
- Mọi lỗi HTTP theo RFC 9457 `ProblemDetail`; không đưa giá trị client gửi vào `detail`.
- Không log `customerRef`, `payoutAccountRef`, số tài khoản.
- Sửa `contracts/openapi/policy.yaml` cùng PR 9a. Không đổi `ClaimApproved.avsc`: hợp đồng hiện có đủ trường.

## 8. Ngoài phạm vi

- Claim API gọi OCR và thẩm định: tuần 10.
- Ngưỡng tự duyệt theo số tiền (D3).
- Hoàn trả hạn mức khi chi thất bại.
- Tài khoản nhận tiền khác tài khoản trích phí.
- Sự kiện `ClaimPaid`.

## 9. Câu hỏi phỏng vấn dự kiến

- **Vì sao hạn mức trừ ở Policy chứ không ở AI hay Payment?** Policy sở hữu hợp đồng và hạn mức (Database-per-Service). AI chỉ đề xuất. Payment chỉ chi đúng con số Policy đã chốt trong cùng transaction với outbox.
- **Hai claim cùng lúc, cái nào được tiền?** Cái lấy được khóa dòng `policy` trước. Cái sau đọc `used_amount` mới và chỉ được phần còn lại; CHECK ở DB chặn nếu code sai.
- **Chi tiền bị timeout thì sao?** Lệnh thành `UNKNOWN` và không gửi lại. Job đối soát hỏi ngân hàng theo `external_ref`. Ngân hàng idempotent nên kể cả khi gửi lặp cũng không ghi có hai lần.
