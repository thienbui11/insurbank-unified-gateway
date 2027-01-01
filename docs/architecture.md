# Kiến trúc InsurBank Unified Gateway

Tài liệu này là bản gộp từ ba tài liệu thiết kế đã chốt ngày 01/12/2026: cấu trúc thư mục Clean Architecture, database schema Payment & Policy, và kịch bản mock data thẩm định bồi thường. Mỗi quyết định có ADR tương ứng trong [`docs/adr/`](adr/).

## 1. Bài toán

Mô phỏng nghiệp vụ **Bancassurance**: khách hàng mua bảo hiểm qua ngân hàng, phí được **trừ tự động (auto-debit)** từ tài khoản thanh toán; khi có sự kiện bảo hiểm, khách gửi ảnh hóa đơn viện phí hoặc sửa xe, hệ thống AI trích xuất, đối soát với quy tắc hợp đồng và đề xuất quyết định bồi thường kèm điểm rủi ro gian lận.

Ba yêu cầu phi chức năng quan trọng nhất, theo thứ tự:

1. **Không bao giờ trừ tiền hai lần** cho cùng một kỳ phí, kể cả khi client retry, Kafka giao lặp, pod crash giữa chừng.
2. **Không mất sự kiện** giữa thay đổi trạng thái trong DB và thông điệp trên Kafka.
3. **AI có thể giải thích và kiểm toán được**: quyết định bồi thường trích dẫn điều khoản; điểm gian lận tính bằng code, không phải "cảm giác" của LLM.

## 2. Thành phần

```mermaid
flowchart TB
    subgraph Edge
        GW[API Gateway<br/>Spring Cloud Gateway BFF<br/>đăng nhập, token relay, CSRF, rate limit]
        KC[Keycloak<br/>realm insurbank]
    end
    subgraph Java["Java 21 + Spring Boot 3 (Maven)"]
        POL[Policy Service]
        PAY[Payment Service]
    end
    subgraph Python["Python 3.12 + FastAPI"]
        AI[AI Intelligent Service<br/>OCR · Claim RAG]
    end
    subgraph Data
        PDB[(policy_db<br/>schema policy)]
        PADB[(payment_db<br/>schema payment + mock_core_bank)]
        VDB[(ai_db<br/>pgvector)]
        R[(Redis 7)]
        K[(Kafka KRaft<br/>+ Schema Registry)]
    end
    GW --> POL & PAY
    GW -. OIDC .- KC
    POL -- OCR, thẩm định --> AI
    POL --- PDB
    PAY --- PADB
    PAY --- R
    AI --- VDB
    POL <--> K
    PAY <--> K
    POL -- đặc trưng hành vi tài khoản --> PAY
```

| Service | Sở hữu dữ liệu | Giao tiếp vào | Giao tiếp ra |
| --- | --- | --- | --- |
| Policy | `policy`, `premium_schedule`, lịch sử trạng thái, hạn mức bồi thường | REST (qua Gateway), Kafka `payment.*` | Kafka `premium-due`, `claim.approved` |
| Payment | `payment`, `idempotency_key`, outbox/inbox, ngân hàng giả lập | REST `POST /payments` (Idempotency-Key), Kafka `premium-due`, `claim.approved` | Kafka `payment.*` |
| AI | `ocr_job` (job OCR bất đồng bộ + cột kiểm toán model/prompt), `policy_chunks` (điều khoản, full-text), `clause_embeddings` (vector bge-m3), `claim_assessments` | REST `/v1/ocr`, `/v1/claims`, Kafka `payment.succeeded` | Vision LLM, Chat LLM |

Hai service Java **không đọc DB của nhau** và không có foreign key chéo. Tham chiếu chéo chỉ là UUID logic, nhất quán cuối cùng qua sự kiện.

## 3. Clean Architecture trong từng service

Cả Java và Python dùng Hexagonal (Ports & Adapters). Phụ thuộc chỉ đi từ ngoài vào trong.

```text
adapter (web, messaging, persistence, bank, ai)  ──►  application (use case + port)  ──►  domain (thuần)
                         ▲                                         │
                         └──────── infrastructure hiện thực port ◄─┘
config / bootstrap: nơi duy nhất nối port với adapter (DI)
```

Quy tắc (được kiểm tra bằng ArchUnit bên Java, `test_domain_purity.py` bên Python):

1. `domain` không import framework: không Spring, JPA, Pydantic, LangChain.
2. `application` chỉ phụ thuộc `domain` và các port (interface / `typing.Protocol`).
3. `@Transactional` đặt ở application service: ranh giới giao dịch là ranh giới use case.
4. Entity JPA tách khỏi domain model, map qua mapper.

Cấu trúc gói chi tiết: xem README từng service trong `services/*/README.md`.

## 4. Luồng thu phí tự động (auto-debit)

```mermaid
sequenceDiagram
    autonumber
    participant Job as DuePremiumJob (Policy)
    participant PDB as policy_db
    participant K as Kafka
    participant PAY as Payment Service
    participant R as Redis
    participant DB as payment_db
    participant Bank as Core Bank (giả lập)

    Job->>PDB: SELECT ... FOR UPDATE SKIP LOCKED (kỳ đến hạn)
    Job->>PDB: TX: schedule → COLLECTING, attempts+1, ghi outbox PremiumDue
    PDB-->>K: OutboxRelay gửi PremiumDue (key = policyId)
    K->>PAY: PremiumDueConsumer
    PAY->>DB: Đọc payment theo khóa autodebit:{scheduleId}:{attempt} — đã có thì trả lại, dừng
    PAY->>R: tryLock("lock:policy:{policyId}", 2s) — không được thì Kafka giao lại sau backoff
    PAY->>DB: TX1: INSERT processed_event (inbox) + INSERT payment PENDING (inbox / partial unique index chặn trùng)
    PAY->>DB: PENDING → PROCESSING (vẫn TX1)
    PAY->>Bank: debit(paymentId, accountRef, amount)  — ngoài transaction
    alt Ngân hàng trả lời
        PAY->>DB: TX2: SUCCEEDED/FAILED + outbox PaymentSucceeded/Failed + idempotency COMPLETED
    else Timeout
        PAY->>DB: TX2: UNKNOWN (không tự retry, chờ đối soát)
    end
    PAY->>R: unlock
    DB-->>K: OutboxRelay gửi PaymentSucceeded / PaymentFailed
    K->>Job: PaymentResultConsumer: inbox + schedule PAID / OVERDUE
```

Điểm thiết kế (chi tiết ở ADR 0006, 0007):

- **Hai transaction ngắn kẹp lời gọi ngân hàng**: không giữ connection DB khi chờ mạng; bản ghi `PENDING` luôn là dấu vết trước khi tiền có thể bị trừ.
- **Chốt cuối chống trùng là partial unique index** `uq_payment_active_per_installment` trên `payment(premium_schedule_id) WHERE status IN ('PENDING','PROCESSING','SUCCEEDED','UNKNOWN')`. Redis lock chỉ giảm tranh chấp.
- **Timeout → `UNKNOWN`**: không tự retry vì tiền có thể đã bị trừ. Job đối soát hỏi ngân hàng bằng `payment.id` (ngân hàng idempotent theo `external_ref`), chỉ tra cứu, không gửi lại lệnh. "Ngân hàng không có lệnh" chỉ được chốt `FAILED` sau khi lệnh hết hạn hiệu lực (`createdAt` + 2 phút, ngân hàng từ chối lệnh đến trễ) cộng khoảng dự phòng lệch đồng hồ (ADR-0012).
- **Khóa idempotency cho luồng Kafka**: `autodebit:{premiumScheduleId}:{collectAttempt}`; lần thu lại sau `FAILED` có khóa mới.
- **Inbox nằm trong TX1**, không phải transaction riêng: commit inbox trước rồi pod chết thì lần giao lại bị bỏ qua và kỳ phí không bao giờ được thu (ADR-0011).
- **Lỗi consumer**: lỗi tạm thời retry vô hạn có backoff (giữ thứ tự theo partition); message hỏng sang `insurbank.policy.premium-due.v1.DLT` (ADR-0011).

## 5. Luồng thẩm định bồi thường

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant POL as Policy Service
    participant AI as AI Service
    participant V as Vision LLM (Gemini / Ollama)
    participant PG as pgvector
    participant K as Kafka
    participant PAY as Payment Service
    C->>POL: Nộp ảnh hóa đơn + policyId
    POL->>AI: POST /v1/ocr/invoices (ảnh, invoiceType, JWT)
    AI->>AI: Lưu job PENDING vào ai_db (trùng ảnh thì trả job cũ)
    AI-->>POL: 202 {jobId}, Location, Retry-After: 5
    Note over AI,V: Worker trong AI Service, ngoài mọi transaction DB
    AI->>V: Đọc ảnh: Gemini (chỉ ảnh SYNTHETIC) → Ollama nếu Gemini không trả lời
    AI->>AI: Kiểm tra cứng bằng code, tra cứu HĐĐT, field_confidence đã đo
    AI->>AI: Ghi kết quả nếu lease_token còn khớp → SUCCEEDED
    POL->>AI: GET /v1/ocr/jobs/{jobId} (lặp theo Retry-After)
    AI-->>POL: 200 {status, result: extraction + findings + review_required}
    POL->>PAY: GET /v1/accounts/{ref}/behavior-features (đặc trưng đã tổng hợp)
    POL->>AI: POST /v1/claims/assess (ocrJobId + dữ kiện hợp đồng, sự cố, lịch sử, Idempotency-Key)
    AI->>AI: Đọc kết quả OCR của cùng chủ sở hữu (hóa đơn, độ tin cậy, nhãn SYNTHETIC)
    AI->>PG: Tra điều khoản của đúng product_version: mã + full-text + vector bge-m3 (trộn RRF)
    AI->>AI: Fraud rules deterministic (+ LLM ≤ 10 điểm)
    AI->>AI: Lưu claim_assessments (unique theo Idempotency-Key)
    AI-->>POL: 201 ClaimAssessment (decision, approvedAmount, citedClauses, fraud)
    POL->>POL: Tự duyệt nếu đủ điều kiện, không thì chờ người duyệt (khóa theo policyId)
    POL->>POL: TX: claim APPROVED + hạn mức + outbox ClaimApproved
    POL-->>K: ClaimApproved (key = policyId)
    K->>PAY: Chi tiền vào tài khoản khách (idempotency key = claim:{claimId})
```

OCR chạy **bất đồng bộ** (ADR-0016): model có thể mất vài giây (Gemini) tới vài phút (Ollama trên CPU), quá dài cho một request HTTP đồng bộ. Job nằm trong bảng `ocr_job` của `ai_db`; worker nhận job bằng `FOR UPDATE SKIP LOCKED` (TX1), gọi model ngoài transaction, rồi ghi kết quả có điều kiện theo `lease_token` (TX2), cùng khuôn với auto-debit của Payment. Chủ sở hữu job là cặp (`azp`, `sub`) của JWT; job của người khác trả 404. Tiền trong JSON là chuỗi thập phân.

Thẩm định thì **đồng bộ** (thiết kế tuần 8, mục 12): phần chậm không có trần (đọc ảnh) đã nằm ở job OCR, còn bước LLM có trần `CLAIM_AUDIT_TIMEOUT_SECONDS`; quá trần thì hồ sơ là `MANUAL_REVIEW` không có số tiền, nên request luôn kết thúc. Hóa đơn, độ tin cậy và nhãn `SYNTHETIC` lấy từ job OCR, không nhận từ client. Kết quả lưu ở `claim_assessments`, retry cùng `Idempotency-Key` nhận lại đúng bản đã lưu.

Phân vai: **AI đề xuất, Java quyết định tiền**. AI không bao giờ tự chi trả. Policy Service trừ hạn mức và ghi outbox `ClaimApproved` trong cùng một transaction, nên `approvedAmount` trong sự kiện là con số cuối cùng; Payment Service chi tiền với idempotency key `claim:{claimId}`, mỗi claim chỉ chi một lần dù sự kiện bị giao lặp.

## 6. Luồng Cross-sell

> **Chưa hiện thực.** Mới có hợp đồng API và prompt nháp: AI Service chưa nhận sự kiện Kafka nào, Payment chưa gọi AI. Đoạn dưới là thiết kế.

Payment phát `PaymentSucceeded` → AI Service consume (confluent-kafka + AvroDeserializer) → gọi `GET /customers/{ref}/transaction-summary?months=3` lấy **bản tổng hợp theo nhóm chi tiêu** (không phải từng giao dịch thô) → phân khúc → sinh thông điệp chào bán cá nhân hóa. Thu phí không phụ thuộc AI Service: AI chậm hay lỗi không làm chậm thanh toán.

## 7. Kafka topics

| Topic | Producer | Consumer | Key | Schema |
| --- | --- | --- | --- | --- |
| `insurbank.policy.premium-due.v1` | Policy | Payment | `policyId` | `PremiumDue.avsc` |
| `insurbank.policy.premium-due.v1.DLT` | Payment (message hỏng) | Vận hành, phát lại tay | `policyId` | `PremiumDue.avsc` hoặc byte gốc |
| `insurbank.payment.succeeded.v1` | Payment | Policy | `policyId` | `PaymentSucceeded.avsc` |
| `insurbank.payment.failed.v1` | Payment | Policy | `policyId` | `PaymentFailed.avsc` |
| `insurbank.payment.succeeded.v1.DLT`, `insurbank.payment.failed.v1.DLT` | Policy (message hỏng hoặc không khớp kỳ phí) | Vận hành, phát lại tay | `policyId` | Schema gốc hoặc byte gốc |
| `insurbank.claim.approved.v1` | Policy | Payment | `policyId` | `ClaimApproved.avsc` |

Key là `policyId` để sự kiện của cùng một hợp đồng vào cùng partition trong mỗi topic. **Thứ tự sự kiện không được bảo đảm từ đầu tới cuối**: Kafka không giữ thứ tự giữa hai topic (`succeeded` và `failed`), và trong một topic thì hai pod cùng gửi outbox (`SKIP LOCKED`) hay một dòng phải gửi lại đều có thể đảo thứ tự. Nghiệp vụ không dựa vào thứ tự đó: mỗi kỳ phí và mỗi hồ sơ được xử lý độc lập, và `PaymentFailed` đến sau khi kỳ đã `PAID` thì bị bỏ qua (`RecordPaymentResultServiceTest`). Producer bật `enable.idempotence=true`, `acks=all`. Header Kafka mang `event_id` (= `outbox_event.id`), `correlation_id`, và `traceparent` của lần gửi (ADR-0025). Subject naming: `TopicNameStrategy`, compatibility `FULL` (ADR-0019). Producer ghi bằng schema của chính bản code đang chạy, không phải bản mới nhất trên Registry (ADR-0020), nên hợp đồng phải được đăng ký trước khi deploy.

## 8. Bảo mật

- Người dùng đăng nhập bằng Keycloak (realm `insurbank`) qua Gateway theo mẫu BFF: Authorization Code + PKCE, token nằm trong phiên phía server, JavaScript không bao giờ thấy token; request từ trình duyệt cần CSRF token (cookie `XSRF-TOKEN`). Client ngoài gọi bằng Bearer, Gateway xác thực như resource server. Thiết kế: [tuần 10](plans/2026-12-21-claim-submission-week10-design.md) mục 3.4, 7, 12.
- Gateway chuyển token người dùng xuống service (`TokenRelay`), service xác thực lại token (zero trust nội bộ) và tự kiểm scope (`claims:submit`, `claims:approve`). Scope chỉ cấp qua vai trò Keycloak. Có đủ scope vẫn chưa đủ: người nộp không quyết định được hồ sơ của chính mình, và API duyệt máy với máy không nhận người dùng (ADR-0022).
- Service gọi service bằng token client-credentials của chính mình (Policy → AI, Policy → Payment với scope `accounts:behavior:read`). AI Service không mở ra trình duyệt.
- `client_id` của idempotency lấy từ claim JWT (`azp`/`sub`), không tin header do client tự gửi.
- Không lưu PII thô: khách hàng chỉ là `customer_ref` (CIF), tài khoản là `debit_account_ref` (token). Ngoại lệ có hạn: kết quả OCR nằm ở `ai_db` cho tới khi job dọn xóa. AI Service bỏ số CCCD người mua trước khi trả kết quả OCR và trước khi lưu báo cáo thẩm định; số model không đọc được vào ô riêng mà in theo kiểu lạ thì mẫu che có thể sót.
- Chỉ dữ liệu giả lập được gửi lên Gemini free tier (ADR-0016): văn bản đi qua `domain/pii/masking.py`; ảnh không che PII được nên phải mang nhãn PNG `data_class=SYNTHETIC`, ảnh không nhãn chỉ đọc bằng Ollama local.
- Prompt injection: văn bản tự do trong hóa đơn nằm trong `free_text_notes`, được bọc trong thẻ `<untrusted_invoice_data>`; kết quả LLM bị chặn bởi kiểm tra cứng bằng code.
- Lỗi trả về theo RFC 9457 `application/problem+json`, không lộ stack trace.

## 9. Quan sát (Observability)

- Mỗi dòng log của Policy và Payment in `[trace=… span=… corr=…]`; AI Service ghi `correlation_id` trong JSON. Khi bật lần vết, mã `corr` cũng là thẻ tìm kiếm trên Jaeger.
- Metrics Micrometer ở `/actuator/prometheus` (Gateway: cổng quản trị 8084, không phải 8080), Prometheus đọc mỗi 15 giây: độ trễ outbox (now − created_at của bản ghi `NEW` cũ nhất), tuổi payment và lệnh chi chờ đối soát, số khoản bồi thường chi thất bại chưa ai xử lý (ADR-0023), kết quả và thời gian gọi ngân hàng, tuổi hồ sơ bồi thường đang xử lý, circuit breaker, khoản thu không khớp nghĩa vụ phí. Lag của consumer đo từ offset đã commit ở broker bằng kafka-exporter (ADR-0018). AI Service có `/metrics` riêng ở cổng 8083 (`prometheus-client`): thời gian và kết quả từng lời gọi model (kể cả lời gọi bị hủy vì quá trần thời gian), số lần chuyển sang model local kèm lý do, số token.
- Cảnh báo là file rule có test (`infra/observability/prometheus`), cách xử lý ở [runbook](runbook-alerts.md). Hai dashboard Grafana "Money flow" và "Claims & AI" nạp từ repo. Chưa có Alertmanager nên chưa ai được nhắn tin.
- Lần vết (ADR-0025): `traceparent` được lưu trong `outbox_event.headers` cùng transaction với sự kiện, `OutboxRelay` nối tiếp rồi gửi qua header Kafka, nên một kỳ phí là một vết qua cả Policy và Payment. Lời gọi ngân hàng trong một vết là một thanh. Chỉ sự kiện nghiệp vụ mới mở vết; thẻ không có trong danh sách cho phép bị bỏ trước khi gửi. Tắt mặc định, bật bằng `MANAGEMENT_OTLP_TRACING_ENDPOINT`; Jaeger nằm trong profile `observability`.
- **Chưa làm:** Gateway, job xử lý hồ sơ và AI Service chưa lần vết: vết của một hồ sơ hiện bắt đầu từ sự kiện `ClaimApproved`. Các bước trước đó lần bằng `correlation_id` trong log.

## 10. Câu hỏi còn mở

| # | Câu hỏi | Mặc định hiện tại |
| --- | --- | --- |
| Q1 | Thu phí qua API thủ công (`MANUAL_API`) có được thu kỳ đang `COLLECTING` bằng auto-debit không? | Không: phải chờ kỳ đó `FAILED` (partial unique index chặn). Hiện thực ở ADR-0013: API chỉ thu lại kỳ có payment mới nhất `FAILED`, còn lại 409 `PAYMENT_IN_PROGRESS` |
| Q2 | ~~Có thêm sự kiện `ClaimApproved` không?~~ | **Đã chốt 01/12:** có, `contracts/events/ClaimApproved.avsc`. Payment chi tiền từ sự kiện này (bảng `disbursement`); khoản chi thất bại do người duyệt chi lại (ADR-0023) |
| Q3 | Hoàn tiền khi tiền đã thu nhưng không khớp nghĩa vụ phí (kỳ đã hủy, hợp đồng không còn hiệu lực, kỳ đã được payment khác trả)? | Policy ghi nhận và báo vận hành (cảnh báo `PaymentNeedsAttention`, metric `policy.payment.results`), hoàn tiền làm tay. Muốn tự động cần sự kiện hoàn tiền Policy → Payment (ADR-0014) |
| Q4 | Kỳ phí đầu của hợp đồng `PENDING_ISSUE` có được thu tự động không? | Chưa: `DuePremiumJob` chỉ thu kỳ của hợp đồng `ACTIVE` hoặc `GRACE`. Quyết định khi làm use case phát hành hợp đồng |
