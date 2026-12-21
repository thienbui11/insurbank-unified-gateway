# Tuần 10: nộp bồi thường trên trang web, Policy điều phối OCR → thẩm định → duyệt

- **Ngày:** 21/12/2026
- **Trạng thái:** Thien duyệt toàn bộ ngày 21/12/2026, kể cả các mục *Claude chọn*.
- **Đầu vào:**
  - [chia việc tuần 7](2026-12-15-claim-assessment-design.md), mục 2: tuần 10 = Claim API Java gọi OCR + thẩm định, đặc trưng giao dịch cho H5, e2e H1/H5, cross-sell gọn; mục tiêu là chạy được kịch bản demo 6 phút;
  - [thiết kế tuần 9](2026-12-18-claim-payout-week9-design.md) (duyệt có khóa, `ClaimApproved`, chi tiền, đối soát);
  - [`architecture.md`](../architecture.md) mục 5, 8; [`claim-mock-data.md`](../claim-mock-data.md) (kịch bản demo, ca H5); `contracts/openapi/ai-service.yaml` (`/v1/ocr/*`, `/v1/claims/assess`);
  - ADR-0006, 0007, 0010, 0012, 0016.

## 1. Ý chính

Các mảnh của luồng bồi thường đã có nhưng chưa nối: AI đọc hóa đơn và thẩm định, Policy duyệt có khóa, Payment chi và đối soát. Tuần 10 nối chúng sau **một trang web** để demo trước người phỏng vấn:

1. Người nhập hồ sơ đăng nhập (Keycloak), chọn hợp đồng, tải ảnh hóa đơn.
2. Policy gửi ảnh sang OCR, chờ, lấy đặc trưng hành vi tài khoản từ Payment, gọi thẩm định.
3. Đủ điều kiện tự duyệt thì Policy duyệt luôn (logic 9a), Payment chi (9b).
4. Ca cần người duyệt hiện nút **Duyệt** cho tài khoản có quyền `claims:approve`.
5. Trang hiện từng bước: JSON OCR, báo cáo thẩm định có trích điều khoản, Fraud Score và từng tín hiệu, trạng thái chi tiền.

Yêu cầu phi chức năng giữ nguyên thứ tự: không chi hai lần, không mất sự kiện, AI đề xuất còn Java quyết định tiền.

## 2. Mục tiêu, không làm, phản mục tiêu

**Mục tiêu**

- Kịch bản demo ở `claim-mock-data.md` chạy trọn trên trang web với AI thật (Gemini cho ảnh `SYNTHETIC`, Ollama local): H1, H4, H5, M4, E3, E2.
- Claim API trong Policy Service, điều phối bằng bảng trạng thái + job nền.
- Payment cung cấp đặc trưng hành vi tài khoản đã tổng hợp cho H5 và trạng thái lệnh chi theo claim.
- Keycloak trong docker-compose; API Gateway có vai thật (đăng nhập, route, kiểm JWT, rate limit, phục vụ trang).
- e2e H1 (tự duyệt → chi) và H5 (đặc trưng từ sổ cái thật → chờ duyệt → người duyệt bấm Duyệt → chi).

**Không làm ở tuần 10**

- Cross-sell (Thien lùi ra sau, 21/12/2026).
- Ngưỡng tự duyệt theo số tiền (D3): giữ mặc định chưa áp, nên H1 21.838.000 vẫn tự duyệt.
- Nhập tay số tiền cho hồ sơ AI không đề xuất được số (LLM quá trần); hoàn hạn mức khi chi thất bại; sự kiện `ClaimPaid`.
- Biển số, đời xe trên hợp đồng xe (chưa có cột): gửi `null`, tín hiệu dựa trên biển số không bật.
- Giao diện đẹp hay responsive: trang chỉ để trình diễn luồng backend.

**Phản mục tiêu** (chạy được vẫn coi là hỏng)

- Bất kỳ lời gọi AI, Payment hay ngân hàng nào nằm trong transaction DB.
- Trang web hoặc client gửi số tiền duyệt mà Policy dùng thẳng: số tiền luôn lấy từ kết quả thẩm định đã lưu, người duyệt chỉ được hạ (mục 5.4).
- Tự duyệt khi thiếu dữ liệu hành vi: thiếu đặc trưng thì không bao giờ tự duyệt (mục 5.3).
- Access token nằm trong JavaScript của trình duyệt.
- Ảnh thật hoặc dữ liệu thật đi lên Gemini (cổng nhãn `SYNTHETIC` bên AI giữ nguyên).
- e2e phụ thuộc LLM thật (chậm, không lặp lại được, CI không có).

## 3. Các phương án đã cân nhắc

### 3.1 Claim API đặt ở đâu (*Thien chọn: Policy*)

| Phương án | Đánh giá |
| --- | --- |
| **Policy Service** | Policy đã sở hữu claim, hạn mức, bước duyệt có khóa; nộp → OCR → thẩm định → duyệt là một máy trạng thái trong một DB. Chọn. |
| Payment Service | Không nắm hạn mức, vẫn phải gọi Policy để duyệt. |
| Service claim riêng | Trái ADR-0001 (4 service), cần ADR mới. |

### 3.2 Điều phối chuỗi bất đồng bộ (*Thien chọn: A*)

| Phương án | Đánh giá |
| --- | --- |
| **A. Bảng trạng thái + job nền trong Policy** | Đúng khuôn đã có (`DuePremiumJob`, outbox relay, worker OCR bên AI): TX ngắn, gọi ngoài ngoài transaction, `FOR UPDATE SKIP LOCKED`, nhiều pod an toàn. Chậm hơn sự kiện vài giây vì poll. Chọn. |
| B. Sự kiện Kafka `OcrJobCompleted` | Cần hợp đồng Avro mới, outbox phía AI, vẫn cần job dọn ca kẹt. Gấp đôi bộ phận để bớt vài giây. |
| C. Đồng bộ trong request | Ollama trên CPU có thể mất vài phút: request treo, Gateway timeout. Loại. |

### 3.3 Đăng nhập (*Thien chọn: Keycloak trong docker-compose*)

Keycloak (`quay.io/keycloak/keycloak`, khoảng 400 MB, tải khi làm 10b) thay cho nhà phát hành token local: có màn hình đăng nhập thật, trả lời được "production xác thực thế nào", lấp món nợ issuer từ trước.

### 3.4 Trang web lấy token thế nào (*Claude chọn: BFF ở Gateway*)

| Phương án | Đánh giá |
| --- | --- |
| **BFF: Gateway là OAuth2 client** (`oauth2Login` + `TokenRelay`) | Trình duyệt chỉ giữ cookie phiên `HttpOnly`; token nằm ở Gateway, được gắn vào request xuống service. Đây là khuyến nghị hiện nay cho ứng dụng trình duyệt (OAuth 2.0 for Browser-Based Apps). Cần chống CSRF cho cookie. Chọn. |
| PKCE trong JavaScript | Ít cấu hình hơn nhưng access token nằm trong JS (lộ khi có XSS); trái phản mục tiêu. |

Client ngoài (Claim API service account, e2e) vẫn gọi bằng Bearer token: Gateway là resource server cho đường `/api/**` có header `Authorization`, và là OAuth2 client cho phiên trình duyệt.

### 3.5 e2e với AI service (*Claude chọn: AI giả lập qua HTTP trong e2e*)

| Phương án | Đánh giá |
| --- | --- |
| **HTTP stub trong e2e** (`E2eAiStub`, JDK `HttpServer` như `E2eIssuer`) | Trả đúng hình dạng OpenAPI của `/v1/ocr/*` và `/v1/claims/assess` cho H1/H5, kiểm request Policy gửi (JWT, `Idempotency-Key`, đặc trưng hành vi). Nhanh, lặp lại được. AI thật đã có unit/integration test và evals trên 12 ca golden; demo dùng AI thật. Chọn. |
| AI service thật với chế độ giả trả kết quả | Trái quy ước AI: `fake` cố ý không bao giờ tự chấp nhận đề xuất (`UnavailableClaimAuditor`, `FakeVisionExtractor({})`). Thêm đường đó vào runtime là mở cửa sau. |
| AI thật + Ollama trong e2e | Chậm (phút mỗi ca), không tất định, CI không có model. |

## 4. Kiến trúc tổng thể

```mermaid
sequenceDiagram
    autonumber
    participant B as Trình duyệt
    participant G as API Gateway (BFF)
    participant KC as Keycloak
    participant POL as Policy
    participant AI as AI Service
    participant PAY as Payment
    B->>G: GET / (trang tĩnh)
    G->>KC: oauth2Login (Authorization Code + PKCE)
    B->>G: POST /api/policy/v1/claims (cookie phiên, CSRF, multipart ảnh)
    G->>POL: TokenRelay: Bearer token người dùng
    POL->>AI: POST /v1/ocr/invoices (token dịch vụ policy-service)
    AI-->>POL: 202 jobId
    POL->>POL: TX: INSERT claim_submission OCR_PENDING
    POL-->>B: 202 claimId
    loop Job nền (mọi pod, SKIP LOCKED)
        POL->>AI: GET /v1/ocr/jobs/{jobId}
        POL->>PAY: GET /v1/accounts/{accountRef}/behavior-features
        POL->>AI: POST /v1/claims/assess (Idempotency-Key)
        POL->>POL: TX: lưu thẩm định (+ duyệt + outbox ClaimApproved nếu tự duyệt)
    end
    B->>G: GET /api/policy/v1/claims/{claimId} (poll)
    B->>G: POST /api/policy/v1/claims/{claimId}/review (người duyệt)
    B->>G: GET /api/payment/v1/disbursements?claimId=
```

Xác thực giữa service: Policy lấy token **client credentials** của client Keycloak `policy-service` (Spring `OAuth2AuthorizedClientManager`), dùng chung cho AI và Payment. Chủ sở hữu job OCR và bản thẩm định bên AI là cặp (`azp`, `sub`) của token này, nên mọi pod Policy đọc được job của nhau.

## 5. Policy: Claim API

### 5.1 Dữ liệu (`V6__claim_submission.sql`)

```text
policy.product: thêm rules_version VARCHAR(40) NULL
    -- UPDATE trong cùng migration: HEALTH_GOLD = 'SK-2026.1', MOTOR_BASIC = 'XE-2026.1'
    -- NULL thì không nộp được claim (422 PRODUCT_RULES_UNKNOWN), không đoán

policy.claim_submission (
    id UUID PK (UUIDv7),
    claim_id VARCHAR(40) UNIQUE,                 -- sinh ở Policy: 'CLM-' || yyyy || '-' || 8 hex của UUIDv7
    policy_id FK policy, benefit, event_date DATE,
    invoice_type VARCHAR(20) CHECK IN ('HOSPITAL','GARAGE'),   -- suy từ line_of_business
    incident JSONB NULL,                         -- dữ kiện sự cố xe do người nhập khai (mục 5.2)
    client_id VARCHAR(255), idempotency_key VARCHAR(128), request_hash CHAR(64),
    submitted_by VARCHAR(64),                    -- sub của người nhập
    status VARCHAR(20) CHECK IN ('OCR_PENDING','ASSESSING','AWAITING_REVIEW',
                                 'APPROVED','REJECTED','FAILED'),
    ocr_job_id UUID NOT NULL,
    assessment_id UUID NULL, assessment JSONB NULL,   -- nguyên văn ClaimAssessment AI trả (kiểm toán)
    behavior_status VARCHAR(20) NULL CHECK IN ('PROVIDED','UNAVAILABLE'),
    failure_code VARCHAR(40) NULL,
    attempts INT, next_attempt_at TIMESTAMPTZ, lease_token UUID NULL, lease_until TIMESTAMPTZ NULL,
    reviewed_by VARCHAR(64) NULL, decided_at TIMESTAMPTZ NULL,
    version BIGINT, created_at, updated_at
)
UNIQUE (client_id, idempotency_key)
CHECK ((status = 'FAILED') = (failure_code IS NOT NULL))
CHECK (status IN ('OCR_PENDING','ASSESSING') OR assessment IS NOT NULL OR status = 'FAILED')
INDEX ix_claim_submission_due (next_attempt_at) WHERE status IN ('OCR_PENDING','ASSESSING')
+ policy.claim_submission_history (append-only, như policy_status_history)
```

- `policy.claim` (9a) giữ nguyên vai trò: dòng quyết định tiền có trừ hạn mức. `claim_submission` là vòng đời hồ sơ; nối bằng `claim_id`.
- Không lưu ảnh và không lưu JSON OCR ở Policy: JSON OCR có tên người mua, địa chỉ. Trang web xem OCR qua endpoint proxy (mục 5.2), đọc từ AI theo yêu cầu. Kết quả OCR bên AI hết hạn sau `OCR_RESULT_RETENTION_DAYS`; hết hạn thì proxy trả 410.
- `assessment` lưu nguyên văn để trả lời "Java đã dựa vào đề xuất nào để chi": đây là bằng chứng kiểm toán, không phải bản sao để tính lại.

### 5.2 API (`contracts/openapi/policy.yaml`)

| Endpoint | Quyền | Ghi chú |
| --- | --- | --- |
| `POST /v1/claims` | `claims:submit` | `multipart/form-data`: `image` (≤ 5 MB, PNG/JPEG), `policyId`, `benefit`, `eventDate`, `incident` (JSON tùy chọn: `declaredDate`, `photoExifDate`, `alcoholMgPerL`, `driverLicenceValid`, `garageIsPartner`, `preRepairSurvey`). Bắt buộc `Idempotency-Key`. Trả `202` + `Location` + `{claimId, status}` |
| `GET /v1/claims/{claimId}` | `claims:submit` hoặc `claims:approve` (*Claude chọn:* công cụ nội bộ, nhân viên có quyền xem mọi hồ sơ; chưa giới hạn theo người nộp) | Trạng thái, `assessment` (decision, số tiền, trích dẫn, tín hiệu gian lận, thư khách), `behaviorStatus`, quyết định cuối và `approvedAmount` nếu có |
| `GET /v1/claims/{claimId}/ocr` | như trên | Proxy `GET /v1/ocr/jobs/{jobId}` của AI bằng token dịch vụ; 410 `OCR_RESULT_PURGED` khi AI đã dọn |
| `POST /v1/claims/{claimId}/review` | `claims:approve` | `{decision: APPROVE|REJECT, approvedAmount?, note?}`, bắt buộc `Idempotency-Key` (mục 5.4) |
| `POST /v1/claims/{claimId}/approval` (9a) | giữ nguyên | Đường cho client đã có đề xuất (giữ để không phá hợp đồng 9a) |

- Idempotency `POST /v1/claims` theo `(client_id, idempotency_key)` như 9a; `request_hash` = SHA-256 của `policyId`, `benefit`, `eventDate`, `incident` đã chuẩn hóa và SHA-256 ảnh. Cùng khóa cùng hash: trả lại `202` cũ với `Idempotent-Replayed: true`. Khác hash: 422 `IDEMPOTENCY_KEY_REUSED`.
- Kiểm trước khi gọi AI: hợp đồng tồn tại, `ACTIVE`/`GRACE`, `eventDate` trong hiệu lực, `benefit` khớp nghiệp vụ sản phẩm, `rules_version` có. Sai thì 422, chưa gọi AI.
- Thứ tự trong request: đọc khóa idempotency (replay) → kiểm hợp đồng → gọi `POST /v1/ocr/invoices` **ngoài transaction** (AI trả job cũ nếu ảnh trùng, nên retry không sinh job thừa) → TX ngắn `INSERT ... ON CONFLICT (client_id, idempotency_key) DO NOTHING`, rỗng thì đọc lại bản đã thắng. Pod chết giữa hai bước chỉ để lại một job OCR mồ côi bên AI, tự hết hạn.
- AI không trả lời khi nộp: `503` + `Retry-After`, chưa ghi gì; client gửi lại cùng khóa.

### 5.3 Job nền `ClaimSubmissionJob` (mọi pod)

Theo đúng khuôn worker OCR bên AI và ADR-0007:

1. **TX nhận việc:** `UPDATE claim_submission SET lease_token = :new, lease_until = now + lease ... WHERE id = (SELECT id ... WHERE status IN ('OCR_PENDING','ASSESSING') AND next_attempt_at <= now ORDER BY next_attempt_at FOR UPDATE SKIP LOCKED LIMIT 1) RETURNING *`. `lease` = timeout thẩm định + biên (mặc định 3 phút), lớn hơn `CLAIM_AUDIT_TIMEOUT_SECONDS` (90 s) của AI.
2. **Ngoài transaction**, theo trạng thái:
   - `OCR_PENDING` (chờ OCR): `GET /v1/ocr/jobs/{jobId}`. Chưa xong: hẹn lại theo `Retry-After`. `FAILED`: hồ sơ `FAILED` với mã của AI. Xong: thẩm định ngay trong cùng lượt.
   - `ASSESSING` nghĩa là OCR đã xong nhưng thẩm định chưa có kết quả (đang thử lại): lượt sau không hỏi lại OCR mà thẩm định luôn. Hồ sơ chỉ được ghi `ASSESSING` khi một lượt phải hẹn lại sau khi OCR đã xong.
   - Thẩm định: lấy đặc trưng hành vi từ Payment (mục 6; trong cùng lượt thử tối đa `behavior-max-attempts` = 3 lần, cách 1 s rồi 2 s), rồi `POST /v1/claims/assess` với `Idempotency-Key = claim:{claimId}:assess`, body gồm `claimId`, `productVersion` = `rules_version`, `ocrJobId`, `policy.effectiveAt` = 00:00 ngày hiệu lực theo `Asia/Ho_Chi_Minh`, `policy.inpatientUsed` = `used_amount` của năm hợp đồng chứa `eventDate` (0 nếu chưa có dòng), `incident`, `history.behavior`. Timeout HTTP 120 s.
3. **TX ghi**, điều kiện `WHERE id = ? AND lease_token = ?` (mất hạn giữ thì bỏ kết quả, log WARN):
   - lưu `assessment`, `assessment_id`, `behavior_status`;
   - **tự duyệt** khi đồng thời: `decision` ∈ {`APPROVE`, `PARTIAL`}, `fraud.score < 30`, `approvedAmount > 0`, `behavior_status = PROVIDED`. Gọi đúng logic duyệt của 9a (`ApproveClaimService`, kênh `AUTO`, `approved_by = system:auto`) **trong cùng transaction**: khóa dòng `policy`, trừ hạn mức, `INSERT claim`, outbox `ClaimApproved`. Hồ sơ `APPROVED`, hoặc `REJECTED` nếu hạn mức đã hết (`LIMIT_EXHAUSTED`);
   - `decision = REJECT`: `REJECTED` (loại trừ, VD M4), không có dòng `claim`, không trừ hạn mức;
   - còn lại (`MANUAL_REVIEW`, `SIU_REFERRAL`, điểm ≥ 30, thiếu đặc trưng hành vi): `AWAITING_REVIEW`.
4. **Lỗi:**
   - AI/Payment không trả lời, 5xx, timeout: `attempts + 1`, hẹn lại theo backoff 10 s → 30 s → 2 phút → 10 phút; quá 8 lần thì `FAILED` (`AI_UNAVAILABLE`). Job OCR hay bản thẩm định bên AI vẫn còn, nên lần sau gửi cùng `Idempotency-Key` nhận lại bản đã lưu, không thẩm định lại.
   - AI 409 `claim-ocr-job-not-ready`: hẹn lại theo `Retry-After`, không tính lần thử.
   - AI 422 (`claim-ocr-result-purged`, `claim-unknown-product-version`...): `FAILED` với mã đó, không thử lại.
   - Payment không trả đặc trưng (lỗi hoặc 404 tài khoản) sau 3 lần thử trong lượt: vẫn thẩm định với `behavior = null` và `behavior_status = UNAVAILABLE`, rồi **không tự duyệt**. AI coi `null` là không có tín hiệu, nên thiếu dữ liệu ngân hàng mà vẫn tự chi thì đúng là ca H5 lọt lưới.

**Gọi lại logic duyệt của 9a trong transaction của người khác.** `ApproveClaimService` hiện tự mở transaction và tự tra idempotency theo `(client_id, idempotency_key)` của request HTTP. Tách phần lõi chạy trong transaction có sẵn (khóa `policy` → kiểm hợp đồng → lấy/tạo `claim_limit` → tính `approved` → `INSERT claim` → outbox) thành một method/bean dùng chung; đường HTTP 9a giữ nguyên hành vi và test. Dòng `policy.claim` sinh từ hồ sơ dùng:

- `client_id = 'policy:claim-submission'`, `idempotency_key = 'submission:' || claim_submission.id`, `request_hash` = SHA-256 của lệnh duyệt dựng từ thẩm định (chống ghi hai dòng `claim` cho một hồ sơ, kể cả khi job chạy lại);
- `claimed_amount` = `assessment.claimedAmount`, `proposed_amount` = số đề xuất (AI, hoặc số người duyệt đã hạ), `decision`, `cited_clauses`, `fraud_score`, `assessment_id` từ thẩm định; `benefit`, `event_date` từ hồ sơ.

**Vì sao duyệt trong cùng TX với lưu thẩm định:** pod chết giữa "đã lưu thẩm định" và "đã duyệt" sẽ để hồ sơ ở trạng thái không ai nhặt lại. Một TX nghĩa là hoặc cả hai, hoặc chưa gì; lượt sau gọi lại `assess` cùng khóa, AI trả bản đã lưu.

### 5.4 Người duyệt: `POST /v1/claims/{claimId}/review`

- Chỉ hồ sơ `AWAITING_REVIEW`. Trạng thái khác: 409 `CLAIM_NOT_AWAITING_REVIEW` (kèm trạng thái hiện tại). Idempotency như các endpoint tiền khác.
- `REJECT`: hồ sơ `REJECTED`, `reviewed_by = sub`, không trừ hạn mức.
- `APPROVE`:
  - `fraud.score >= 60` (SIU): 422 `CLAIM_SIU_REFERRAL`, không ai duyệt được (khớp CHECK 9a);
  - số tiền = `approvedAmount` trong request nếu có, nếu không thì `assessment.approvedAmount`. Phải `> 0` và `<= assessment.coveredAmount` (trần code tính theo điều khoản). Người duyệt hạ được, không nâng được. Không có số nào hợp lệ (VD H5 AI tạm giữ, không ghi số và người duyệt không nhập): 422 `CLAIM_AMOUNT_REQUIRED`;
  - gọi `ApproveClaimService` kênh `MANUAL` (`approved_by = sub` người duyệt), cùng TX đổi hồ sơ sang `APPROVED`/`REJECTED (LIMIT_EXHAUSTED)`. Hạn mức vẫn cắt lần cuối ở đây.
- Mỗi quyết định ghi `claim_submission_history` kèm người duyệt và số tiền.

### 5.5 Cấu hình Policy

`insurbank.claim-submission.*`: `enabled`, `poll-interval-ms` (1000), `lease` (3m), `max-attempts` (8), `behavior-max-attempts` (3); `insurbank.ai.base-url`, `insurbank.payment.base-url`; Spring Security OAuth2 client registration `policy-service` (client credentials, token-uri Keycloak). Client HTTP có timeout và circuit breaker Resilience4j như `adapter.out` của Payment.

## 6. Payment: dữ liệu cho Policy và trang web

### 6.1 Đặc trưng hành vi tài khoản (H5)

- `GET /v1/accounts/{accountRef}/behavior-features?asOf=YYYY-MM-DD`, quyền `accounts:behavior:read` (chỉ client `policy-service`). Trả đúng ba trường AI nhận, **không trả giao dịch thô**:
  - `accountAgeDays`: số ngày từ ngày mở tài khoản tới `asOf`;
  - `salaryCredits3m`: số bút toán có nhóm `SALARY` trong 3 tháng trước `asOf`;
  - `thirdPartyCreditBeforePremium`: có bút toán có `TRANSFER_IN` trong 7 ngày trước một bút toán nợ `PREMIUM` trong 3 tháng đó.
- Port mới `AccountActivityPort` (đọc hoạt động tài khoản; production là API core banking), tách khỏi `CoreBankPort` vì đây là đọc, không di chuyển tiền. Hiện thực local `MockAccountActivityAdapter` đọc `mock_core_bank.ledger_entry` và ngày mở tài khoản. Công thức ba đặc trưng nằm ở `domain` Payment (Java thuần, unit test theo ngày biên: đúng 7 ngày, đúng 3 tháng).
- Ngày mở tài khoản: `mock_core_bank.account` chưa có cột này. Thêm `db/migration-local/V10__mock_core_bank_account_opened.sql` (`opened_on DATE NULL`); seed H5 đặt `2026-09-15`. Vì Flyway gộp hai location, **migration production tiếp theo của Payment thành V11**: cập nhật `CLAUDE.md` gốc và `services/payment-service/CLAUDE.md`. `opened_on` null thì `accountAgeDays = null`.
- D2 (tín hiệu "không có lương", Luật 91/2025 coi giao dịch ngân hàng là dữ liệu nhạy cảm) giữ mặc định: vẫn gửi `salaryCredits3m`. Chỉ số đếm rời Payment, không có tên người chuyển hay số tiền.

### 6.2 Trạng thái chi theo claim

`GET /v1/disbursements?claimId=`, quyền `claims:submit` hoặc `claims:approve`: `status`, `amount`, `bankReference` (khi `SUCCEEDED`), `failureCode`, `completedAt`. Không có tài khoản nhận. Trang web hiện "Đã chi" mà Policy không cần biết kết quả chi (vẫn chưa có `ClaimPaid`).

## 7. Keycloak, Gateway và trang web (10b)

- **Keycloak** trong `infra/docker/docker-compose.yml`, cổng host 9000 (khớp `JWT_ISSUER_URI` mặc định `http://localhost:9000/realms/insurbank`), chế độ dev, nạp `infra/keycloak/insurbank-realm.json` bằng `--import-realm`:
  - client `insurbank-web` (confidential, dùng bởi Gateway, Authorization Code + PKCE);
  - client `policy-service` (service account, scope `ai:use`, `accounts:behavior:read`);
  - client scope `claims:submit`, `claims:approve`, `claims:approve:auto`;
  - người dùng demo giả lập `officer` (`claims:submit`) và `reviewer` (`claims:submit`, `claims:approve`), mật khẩu đặt trong `.env.example` kèm cảnh báo chỉ dùng local.
- **Gateway** (Spring Cloud Gateway WebFlux, cổng 8080):
  - route `/api/policy/**` → Policy, `/api/payment/**` → Payment (bỏ tiền tố); `/api/ai/**` không mở ra trình duyệt;
  - phiên trình duyệt: `oauth2Login` + `TokenRelay`, cookie `HttpOnly`, `SameSite=Lax`, CSRF bằng cookie token cho JavaScript;
  - Bearer token: resource server (cùng issuer), cho client ngoài;
  - rate limit Redis theo người dùng (`sub`) trên `POST /api/policy/v1/claims` và `.../review`;
  - giới hạn kích thước body cho upload (6 MB);
  - phục vụ trang tĩnh ở `/`.
- **Trang web** (`services/api-gateway/src/main/resources/static/`, HTML + JavaScript thuần, không Node):
  - form nộp: chọn hợp đồng (ô nhập `policyId`, kèm danh sách hợp đồng seed cho demo), quyền lợi, ngày sự cố, ảnh, dữ kiện xe tùy chọn;
  - màn hồ sơ: poll `GET /claims/{id}` mỗi 2 s tới trạng thái cuối; thẻ OCR (JSON), thẻ thẩm định (quyết định, số tiền, điều khoản trích, thư khách), thẻ Fraud Score (từng tín hiệu: mã, điểm, bằng chứng), thẻ đặc trưng hành vi (H5), thẻ chi tiền;
  - nút **Duyệt** / **Từ chối** chỉ hiện khi người dùng có `claims:approve` và hồ sơ `AWAITING_REVIEW`; ô số tiền điền sẵn đề xuất AI, ghi rõ trần;
  - nút demo E2: nộp **đồng thời hai hồ sơ** trên hợp đồng ca E2 (đã dùng 92 triệu). Cả hai lúc thẩm định đều thấy "còn 8 triệu" nên AI đề xuất mỗi hồ sơ tối đa 8 triệu; Policy cắt lần cuối dưới khóa dòng `policy`, nên một hồ sơ `APPROVED` 8 triệu, hồ sơ kia `REJECTED` (`LIMIT_EXHAUSTED`). Đây chính là lý do Java phải quyết định tiền.
- **Runbook demo** trong `README.md` gốc (tiếng Anh): `make infra-up`, seed, chạy ba service + Gateway, tạo ảnh golden (`evals.datagen`), đăng nhập `officer`/`reviewer`, thứ tự ca.

## 8. Chia PR

| PR | Nội dung | Kiểm chứng |
| --- | --- | --- |
| 10a `feat/policy-claim-submission` | Policy: V6, Claim API, `ClaimSubmissionJob`, client AI/Payment (OAuth2 client credentials, Resilience4j), review; Payment: `AccountActivityPort`, đặc trưng hành vi, V10 local, `GET /v1/disbursements`; OpenAPI policy/payment; seed | Unit (máy trạng thái hồ sơ, luật tự duyệt, trần người duyệt, công thức đặc trưng ở biên); IT Policy với AI giả bằng MockWebServer: nộp → tự duyệt → `ClaimApproved`; 5 pod chạy job cùng lúc chỉ một lần thẩm định và một lần duyệt; mất hạn giữ; AI 5xx rồi hồi; thiếu đặc trưng → `AWAITING_REVIEW`; review APPROVE/REJECT/SIU/quá trần; IT Payment đặc trưng trên sổ cái H5 seed |
| 10b `feat/gateway-keycloak-web` | Keycloak + realm, Gateway (BFF, route, resource server, rate limit), trang web, runbook | IT Gateway (route, 401 không token, CSRF, rate limit) với Keycloak giả; chạy demo tay đủ 6 ca, ghi thời gian từng ca vào báo cáo |
| 10c `test/e2e-claim-submission` | `tests/e2e`: AI stub, client credentials trong `E2eIssuer` (endpoint token), seed hợp đồng H1/H5 và sổ cái H5 | H1: nộp → tự duyệt → chi đúng một lần; H5: đặc trưng `accountAgeDays`, `salaryCredits3m = 0`, `thirdPartyCreditBeforePremium = true` đến đúng AI stub → `AWAITING_REVIEW` → người duyệt duyệt → chi đúng một lần; nộp lại cùng khóa không sinh hồ sơ thứ hai |

## 9. Rủi ro và câu hỏi còn mở

- **Ollama trên CPU chậm** (OCR có thể vài phút): demo nên dùng Gemini cho ảnh `SYNTHETIC`; trang hiện tiến độ để chờ không bị coi là treo. Ghi thời gian thật vào báo cáo demo.
- **Keycloak chạy dev mode, H2 trong container:** chỉ cho local; production cần DB riêng, TLS, không `start-dev`.
- **D3 chưa chốt:** nếu Thien chốt ngưỡng 10 triệu, H1 sẽ sang `AWAITING_REVIEW`; luật tự duyệt ở mục 5.3 chỉ cần thêm một điều kiện.
- **Nhãn README "Week 6 of 12"** đã cập nhật thành "Week 10 of 12" ở 10a; runbook demo thêm ở 10b (mục "Claim demo runbook" của `README.md`).

## 10. Để lại cho người hiện thực

Tên class cụ thể ngoài các tên đã nêu, cách chia package theo `package-info.java` hiện có, chi tiết CSS của trang, thứ tự cột trong migration, tên metric (theo mẫu `policy.claim_submission.*`).

## 11. Điểm lệch khi hiện thực 10a

Ghi lại để người đọc thiết kế không ngạc nhiên khi đọc code. Không điểm nào đổi kiến trúc hay ADR.

| Thiết kế | Hiện thực | Vì sao |
| --- | --- | --- |
| `claim_id` = `CLM-yyyy-` + 8 hex của UUIDv7 | 12 hex **cuối** | 8 hex đầu của UUIDv7 là mốc thời gian: các hồ sơ nộp cùng phút sẽ trùng tiền tố, và 32 bit dễ đụng. 12 hex cuối là phần ngẫu nhiên (48 bit) |
| `claim_submission` không có lý do từ chối, idempotency của review | Thêm `rejection_reason` (`AI_REJECTED`, `LIMIT_EXHAUSTED`, `REVIEWER_REJECTED`) và `review_client_id`, `review_idempotency_key`, `review_request_hash` (UNIQUE theo cặp khóa) | `REJECTED` cần biết vì sao (CHECK cùng trạng thái); `POST /review` là endpoint đổi tiền nên bắt buộc Idempotency-Key như các endpoint khác |
| `Idempotency-Key` của assess = `claim:{claimId}:assess` | `claim:{claimId}:assess:{16 hex SHA-256 đầu vào}` | Đầu vào có thể đổi giữa hai lượt (Payment lúc có lúc không, hạn mức đã dùng tăng vì claim khác). Khóa cố định thì AI trả 422 `idempotency-key-reused` và hồ sơ kẹt `FAILED`; khóa theo nội dung thì lượt lại cùng đầu vào vẫn nhận bản đã lưu, đầu vào mới thì thẩm định theo dữ liệu mới |
| Luật tự duyệt (mục 5.3) | Thêm điều kiện "có điều khoản trích dẫn" | Báo cáo không trích điều khoản nào thì không giải thích được vì sao chi (yêu cầu 3 của dự án) |
| Lõi 9a từ chối khi tự duyệt (VD hợp đồng vừa mất hiệu lực trong lúc chờ AI) | Hồ sơ ở lại `AWAITING_REVIEW`, log WARN | Không tự chi, nhưng cũng không tự từ chối thay người: người duyệt thấy lý do khi bấm Duyệt (422 với mã của lõi) |
| IT Policy dùng MockWebServer | AI, Payment và endpoint token giả bằng `HttpServer` của JDK (`ServiceStubs`) | Không thêm thư viện test; stub giữ đúng các điểm hợp đồng dễ sai (411 khi thiếu `Content-Length`, 401 khi thiếu Bearer, trả lại bản đã lưu theo khóa) |
| `failure_code VARCHAR(40)` | `VARCHAR(60)`; mã AI chỉ nhận dạng `[A-Za-z0-9_.-]{1,56}` | Mã OCR có tiền tố `OCR_` cộng mã của AI; văn bản tùy ý từ dịch vụ khác không vào cột |
| `client_id VARCHAR(255)` | `VARCHAR(64)` | Khớp giới hạn `azp`/`sub` mà `ClaimController` của 9a đã kiểm |

## 12. Điểm lệch khi hiện thực 10b

Cùng mục đích như mục 11. Không điểm nào đổi kiến trúc hay ADR.

| Thiết kế | Hiện thực | Vì sao |
| --- | --- | --- |
| Realm có scope `claims:approve:auto`, client `policy-service` có `ai:use` | Không tạo hai scope này | Chưa có client nào của realm dùng: job tự duyệt của 10a chạy trong Policy (không qua scope), AI chỉ kiểm chữ ký, `iss`, `exp`, `sub`. Scope thừa là quyền cấp sẵn mà không ai kiểm. Thêm khi có client hệ thống gọi API duyệt của 9a |
| Không nói tới scope mặc định | Realm khai báo luôn client scope `basic` (mapper `sub`) và `profile` | Khi file import liệt kê `clientScopes`, Keycloak không tự tạo scope mặc định nữa; thiếu `basic` thì access token không có `sub`, mà Policy lấy `submittedBy` và Gateway lấy khóa rate limit từ `sub` |
| Scope cấp theo người dùng | Scope chỉ đi qua vai trò: `claims:submit` ↔ `claims-submitter`, `claims:approve` ↔ `claims-approver`, client `fullScopeAllowed = false` | Keycloak chỉ đưa client scope có role scope mapping vào token khi người dùng giữ vai trò đó (đã kiểm trên Keycloak thật: `officer` không có `claims:approve`) |
| Trang web tự biết người dùng và scope | Endpoint `GET /api/me` của Gateway trả `username` và danh sách scope, không trả token | BFF không đưa token cho JavaScript; trang cần biết scope để hiện nút Duyệt (Policy vẫn kiểm lại scope, nút chỉ là giao diện) |
| Rate limit theo `sub` | Khóa = `routeId:sub`; thêm giới hạn 20/40 cho `/api/payment/**` (cấu hình cũ của Gateway đã có) | `RequestRateLimiter` chỉ dùng giá trị của `KeyResolver` làm khóa, không tự thêm route; thiếu `routeId` thì poll trạng thái chi tiêu chung xô với nộp hồ sơ |
| `TokenRelay` mặc định | Authorized client lưu trong `WebSession` (`WebSessionServerOAuth2AuthorizedClientRepository`) | Kho mặc định giữ token trong bộ nhớ theo tên người dùng, sống lâu hơn phiên; lưu theo phiên thì đăng xuất hoặc hết phiên là token mất theo. Phiên vẫn ở bộ nhớ nên Gateway chạy **một instance**; nhiều instance cần Spring Session Redis |
| Không nói tới đăng xuất | `POST /logout` (có CSRF) hủy phiên Gateway rồi chuyển sang `end_session` của Keycloak (RP-initiated logout) | Chỉ hủy phiên Gateway thì lần đăng nhập sau Keycloak tự đăng nhập lại bằng phiên SSO cũ, không đổi được người dùng `officer` ↔ `reviewer` |
| Không nói tới header chuyển tiếp | Gateway bỏ `Cookie` và `X-XSRF-TOKEN` trước khi chuyển xuống service; thêm CSP chặt (`script-src 'self'`, không inline) | Service phía sau chỉ cần Bearer token, không cần mã phiên của trình duyệt; CSP chặn script lạ nếu có chỗ lọt XSS |
| Thẻ đặc trưng hành vi (H5) | Thẻ hiện `behaviorStatus` và bằng chứng của tín hiệu `BEHAVIOR_ANOMALY` | Policy không lưu đặc trưng thô (chỉ lưu báo cáo AI), còn bằng chứng của tín hiệu đã nêu đủ con số cần giải thích |
| Danh sách hợp đồng seed trên form | Ô chọn "ca demo" (H1, H4, H5, M4, E3, E2, tự nhập) điền sẵn `policyId`, quyền lợi, ngày, dữ kiện xe | Người demo không phải nhớ UUID; ảnh vẫn phải chọn tay vì trình duyệt không cho trang tự đọc file |
| IT Gateway với Keycloak giả | `FakeKeycloak` (JDK `HttpServer`: discovery, JWKS, `/auth`, `/token` kiểm PKCE S256, `/logout`) + `KeycloakRealmTest` (unit, đọc thẳng file realm) | Không cần container Keycloak (khởi động 30-60 s) trong CI; Keycloak thật được kiểm tay: token `officer`, `reviewer`, `policy-service` có đúng `iss`, `sub`, `scope` |
| Không nói tới CI Gateway | `.github/workflows/gateway-ci.yml` chạy `mvn verify` khi đổi `services/api-gateway/**` hoặc `infra/keycloak/**` | `KeycloakRealmTest` nằm ở Gateway nên sửa realm cũng phải chạy CI |
| Demo E2: cả hai hồ sơ cùng thấy "còn 8 triệu", hồ sơ thứ hai `LIMIT_EXHAUSTED` | Với **một** instance Policy, hồ sơ thứ hai bị AI từ chối (`ANNUAL_LIMIT`) vì được thẩm định sau khi hồ sơ đầu đã duyệt | Job của mỗi pod xử lý hồ sơ lần lượt. Tiền vẫn đúng (chi một lần 8 triệu); đường khóa `policy` cần từ hai pod và đã có IT chứng minh. Xem [báo cáo demo](../evals/2026-12-claim-demo-week10.md) |
| Demo chạy trên trang web với AI thật | Đã chạy đủ 6 ca qua Gateway với Keycloak thật và Ollama `qwen3-vl:4b-instruct` trên CPU; trình duyệt thay bằng script | OCR 8–12 phút mỗi ảnh, LLM 1–15 phút: phải nâng `CLAIM_AUDIT_TIMEOUT_SECONDS` và `insurbank.ai.assess-timeout` bằng tham số. Demo 6 phút cần Gemini hoặc GPU (báo cáo demo) |

## 13. Điểm lệch khi hiện thực 10c

Cùng mục đích như mục 11. Không điểm nào đổi kiến trúc, ADR hay code service: mọi thứ nằm trong `tests/e2e`, Policy và Payment chỉ nhận thêm tham số dòng lệnh.

| Thiết kế | Hiện thực | Vì sao |
| --- | --- | --- |
| Seed hợp đồng H1/H5 và sổ cái H5 | Test tự chèn hợp đồng, tài khoản và sổ cái bằng SQL, ngày tính lùi từ ngày chạy; H1 cũng có sổ cái (3 kỳ lương) | `mock-data/seed` dùng ngày cố định năm 2026, còn đặc trưng hành vi chỉ nhìn 3 tháng trước ngày sự kiện và ngày sự kiện không được ở tương lai. H1 cần sổ cái vì luật tự duyệt đòi `behavior_status = PROVIDED` |
| Stub AI trả đúng hình dạng OpenAPI cho H1/H5 | Stub chọn báo cáo theo nhãn PNG `doc_id` mà bộ sinh dữ liệu ghi lên ảnh vàng (`golden-H1`, `golden-H5`); test tự tạo một PNG nhỏ mang đúng hai nhãn `data_class=SYNTHETIC` và `doc_id` | Không cần kênh phụ báo cho stub "đây là ca nào", và stub so SHA-256 để biết ảnh đi qua Policy nguyên vẹn. Ảnh vàng thật nằm trong `mock-data/claims/generated/`, không có trong git (sinh lại từ seed, ADR-0015): lần chạy CI đầu của PR hỏng vì thiếu file, còn máy local có sẵn ảnh nên không thấy |
| Stub kiểm đặc trưng hành vi | Stub trả báo cáo cố định theo `golden_cases.json` (H5: điểm 50, không có số đề xuất), không tự tính điểm từ đặc trưng; test so request stub nhận được với con số Payment tính từ sổ cái | Tính lại điểm trong stub là chép luật của AI sang Java test. Điều cần chứng minh là dữ liệu đi đúng đường Payment → Policy → AI |
| Endpoint token trong `E2eIssuer` | Client `policy-service` đăng ký với secret sinh mỗi lượt chạy và scope được phép; scope ngoài danh sách bị `invalid_scope` | Không có secret cố định nào trong repo; cấu hình scope sai lộ ra ở test thay vì bị cắt lặng lẽ |
| Không nói Policy gọi Payment pod nào | Pod Policy thứ *n* gọi pod Payment thứ *n*; pod Payment khởi động trước trong mỗi cặp | Cổng của pod chỉ biết khi khởi động; production đi qua Service/load balancer nên điều này không ảnh hưởng điều được kiểm |
| H1: nộp → tự duyệt → chi một lần; nộp lại cùng khóa | 6 lần nộp song song cùng khóa qua 2 pod: một hồ sơ, đúng một lần tạo, một job OCR, một lần thẩm định; cùng khóa khác nội dung → 422 | Gửi lặp tuần tự chỉ đi đường "tìm thấy khóa"; gửi song song mới đi tới `INSERT ... ON CONFLICT DO NOTHING` |
| H5: người duyệt duyệt → chi một lần | Thêm: duyệt không kèm số → 422 `CLAIM_AMOUNT_REQUIRED`; bấm lại cùng khóa sang pod khác → `Idempotent-Replayed: true`, vẫn chi một lần | AI giữ số đề xuất (`approvedAmount = null`) thì Java không tự nghĩ ra số; endpoint duyệt là endpoint đổi tiền nên phải chịu được gửi lại |
| Không nói tới token khi gọi AI | Sau mỗi test kiểm mọi lời gọi AI mang token của chính Policy (`azp = policy-service`), kèm `X-Correlation-Id` = mã hồ sơ | Policy không được chuyển tiếp token người dùng sang AI: chủ sở hữu job OCR bên AI phải là Policy để job đọc lại được job của chính nó |
| Không nói tới hàm kiểm chung | `PayoutChecks` (lệnh chi, ghi có, bút toán, số dư) tách ra từ `ClaimPayoutEndToEndIT`, dùng cho cả hai lớp test | Bất biến "không chi hai lần" nhìn từ ngân hàng chỉ nên viết một chỗ |
| Không nói tới CI | `e2e.yml` chạy thêm khi đổi `contracts/openapi/**` | Stub bám hợp đồng OpenAPI của AI |
| Không nói tới cổng của pod | `ServiceProcess` chọn cổng ngẫu nhiên trong 20000-29999 thay vì `new ServerSocket(0)` | Chạy đủ bộ e2e trên Windows, 2/3 môi trường chết vì "Port ... already in use": cổng hệ điều hành cấp nằm trong dải động, và trong 15-30 s chờ Spring khởi động, kết nối ra ngoài (JDBC, Kafka, Redis) có thể được cấp đúng cổng đó (pod Policy cùng cặp nhận cổng liền kề, nên không phải hai pod trùng nhau). Dải 20000-29999 nằm ngoài dải động của Windows và Linux |
