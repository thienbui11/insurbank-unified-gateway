# Chi lại khi lệnh chi bồi thường thất bại

- **Ngày:** 29/12/2026
- **Trạng thái:** Thien chọn cách A và **duyệt thiết kế này ngày 29/12/2026**, gồm cả ba điểm ở mục 8. Kế hoạch: [2026-12-29-payout-retry-plan.md](2026-12-29-payout-retry-plan.md).
- **Sửa sau khi duyệt** (cùng ngày, không đổi quyết định nào): thử `V11` trên PostgreSQL 16 nên có thêm `ix_disbursement_claim` và mục 7.1; 202 trả cho cả `PROCESSING`; số ADR thành 0023 vì 0022 đã dùng cho luật bốn mắt.
- **Đầu vào:** [thiết kế chi tiền tuần 9](2026-12-18-claim-payout-week9-design.md) (mục 5, và "ngoài phạm vi" ở mục 8), [ADR-0006](../adr/0006-idempotency-and-locking.md), [ADR-0007](../adr/0007-auto-debit-two-short-transactions.md), [ADR-0012](../adr/0012-payment-reconciliation.md), [ADR-0013](../adr/0013-manual-api-recollects-failed-installments.md), [ADR-0021](../adr/0021-stateless-services-on-kubernetes.md), [ADR-0022](../adr/0022-submitter-never-decides-own-claim.md).

## 1. Vấn đề

Hồ sơ đã duyệt mà ngân hàng từ chối lệnh chi thì khách không nhận được tiền, và hệ thống không có đường đi tiếp:

| Hiện nay | Hệ quả |
| --- | --- |
| Payment ghi `FAILED`, không cảnh báo nào bật. `payment.bank.calls` có đếm lượt ngân hàng từ chối, nhưng không cho biết khoản nào còn chờ xử lý | Chỉ người mở đúng hồ sơ đó mới biết |
| `FAILED` là trạng thái cuối, khóa `claim:{claimId}` chỉ cho một lệnh chi | Muốn chi lại phải sửa database |
| Hóa đơn đã gắn với hồ sơ đã duyệt (ADR-0017), hạn mức đã trừ | Khách nộp lại hóa đơn đó cũng bị từ chối |

Đã gặp ở demo tuần 10: E3 thất bại `ACCOUNT_NOT_FOUND`, E2 thất bại `ACCOUNT_BLOCKED` ([báo cáo](../evals/2026-12-claim-demo-week10.md)). Nguyên nhân là dữ liệu ngân hàng giả lập, đã sửa trong seed, nhưng khoảng trống thì vẫn còn.

## 2. Mục tiêu và giới hạn

**Mục tiêu**

1. Người duyệt chi lại được một lệnh đã `FAILED`, không cần đụng database.
2. **Một hồ sơ không bao giờ được chi hai lần**, dù bấm nhiều lần, nhiều người cùng bấm, mất phản hồi hay pod chết.
3. Có cảnh báo khi còn khoản chi thất bại chưa ai xử lý; tự tắt khi đã xử lý.

**Không làm**

- **Đổi tài khoản nhận.** Chi lại luôn vào tài khoản cũ, đúng số tiền cũ. Đổi người nhận tiền là đường gian lận quen thuộc, cần kiểm chủ tài khoản và hai người duyệt, nên phải thiết kế riêng. Tài khoản đã đóng hoặc không tồn tại vẫn xử lý tay (mục 4.6).
- **Tự động chi lại.** Tài khoản bị khóa thì gửi lại ngay vẫn bị từ chối; phải có người xác nhận với khách trước.
- **Báo kết quả chi về Policy** (`ClaimPaid`), hoàn hạn mức, mở lại hóa đơn.

## 3. Phương án (*Thien chọn: A*)

| | **A. Chi lại ở Payment** | B. Chi lại qua Policy | C. Hủy duyệt, hoàn hạn mức |
| --- | --- | --- | --- |
| Cách làm | Payment tạo lệnh chi mới từ lệnh đã thất bại | Payment báo Policy; Policy gửi yêu cầu chi mới | Payment báo Policy; Policy hủy lần duyệt, trả hạn mức và hóa đơn |
| Phải sửa | Payment, trang web, một cảnh báo | Hai service, hai sự kiện mới | Hai service, một sự kiện mới, thêm trạng thái hồ sơ |
| Được | Nhỏ nhất, cùng kiểu với thu lại kỳ phí (ADR-0013) | Policy biết tiền đã tới khách chưa | Khách nộp lại được |
| Mất | Policy vẫn không biết kết quả chi | Nhiều chỗ có thể hỏng hơn | Khách làm lại từ đầu dù đã được duyệt |

Chọn A vì số tiền đã được quyết định đúng, chỉ khâu chuyển tiền hỏng, và Payment có đủ dữ liệu để làm lại. B và C vẫn thêm được sau này. Nếu làm C thì phải chặn chi lại **trước khi** hủy duyệt.

## 4. Thiết kế

### 4.1 Mỗi lần chi lại là một lệnh mới

Chi lại tạo một dòng `disbursement` mới, có `id` mới. Không mở lại dòng cũ, vì `id` là mã lệnh gửi ngân hàng (`external_ref`) và ngân hàng idempotent theo mã đó: gửi lại mã cũ chỉ nhận lại lời từ chối cũ. Dòng mới cũng có hạn hiệu lực 2 phút của riêng nó, nên đối soát (ADR-0012) dùng nguyên như cũ.

Chỉ lệnh `FAILED` được chi lại. Trạng thái này chỉ được ghi khi **chắc chắn tiền chưa đi**: ngân hàng từ chối, hoặc ngân hàng không có lệnh sau khi lệnh đã hết hạn. `UNKNOWN` không bao giờ chi lại được.

### 4.2 Database (`V11__disbursement_retry.sql`)

```sql
ALTER TABLE payment.disbursement
    ADD COLUMN retry_of     UUID REFERENCES payment.disbursement(id),  -- lệnh FAILED được chi lại; NULL = lần đầu
    ADD COLUMN requested_by VARCHAR(64),                               -- sub của người bấm; NULL = lần đầu, tự động
    DROP CONSTRAINT ck_disbursement_key,
    ADD CONSTRAINT ck_disbursement_key CHECK (idempotency_key =
        CASE WHEN retry_of IS NULL THEN 'claim:' || claim_id ELSE 'retry:' || retry_of END),
    ADD CONSTRAINT ck_disbursement_requested_by CHECK ((retry_of IS NULL) = (requested_by IS NULL));

CREATE UNIQUE INDEX uq_disbursement_active_per_claim ON payment.disbursement (claim_id) WHERE status <> 'FAILED';
CREATE INDEX ix_disbursement_failed ON payment.disbursement (id) WHERE status = 'FAILED';  -- gauge ở mục 4.5
CREATE INDEX ix_disbursement_claim ON payment.disbursement (claim_id);                    -- GET ?claimId=
```

Hai ràng buộc chống chi trùng, mỗi cái chặn một kiểu lỗi:

| Ràng buộc | Chặn |
| --- | --- |
| `uq_disbursement_idempotency` (có từ V8), khóa `retry:{id lệnh thất bại}` | Bấm nhiều lần, nhiều người cùng bấm: một lệnh thất bại chỉ sinh **một** lệnh chi lại |
| `uq_disbursement_active_per_claim` (mới) | Mọi đường vào khác, kể cả code sai hay câu SQL tay: một hồ sơ chỉ có **một lệnh chưa thất bại** |

Ràng buộc thứ hai cùng vai trò với `uq_payment_active_per_installment` của thu phí. Điều kiện viết là "khác `FAILED`" chứ không liệt kê trạng thái, để trạng thái thêm sau này mặc định bị chặn.

Quy tắc cũ "mỗi hồ sơ một lệnh chi" thành "mỗi hồ sơ một lệnh chi còn hiệu lực": ghi ở **ADR-0023**.

**Câu `INSERT` phải đổi.** Hiện là `ON CONFLICT (idempotency_key) DO NOTHING`, chỉ bỏ qua xung đột trên đúng index đó. Có thêm unique index thứ hai, hai luồng chèn cùng lúc có thể đụng ở index mới và nhận lỗi, làm hỏng cả TX1. Đổi thành `ON CONFLICT DO NOTHING` (không nêu cột thì PostgreSQL xét mọi unique index), rồi đọc lại theo khóa; không thấy thì ném lỗi, để xung đột lạ không bị nuốt.

### 4.3 Luồng xử lý (`RetryDisbursementService`)

```text
(đọc)  Tìm lệnh theo id. Không có → 404.
       Lệnh này đã được chi lại → trả lệnh chi lại đó, không gọi ngân hàng.
       SUCCEEDED → 409. PENDING, PROCESSING, UNKNOWN → 409.
TX1    INSERT lệnh mới PENDING → PROCESSING. Bên khác vừa chèn trước → trả lệnh của họ.
---    Gọi ngân hàng ngoài transaction, một lần, không tự gửi lại.
TX2    SUCCEEDED / FAILED / UNKNOWN.
```

- Hồ sơ, tài khoản, số tiền chép từ lệnh thất bại. Client không gửi giá trị nào nên không thể sửa số tiền hay nơi nhận.
- Bước gọi ngân hàng và chốt kết quả tách từ `ExecuteDisbursementService` thành `BankCreditStep`, hai luồng dùng chung, như `BankDebitStep` của thu phí.
- Không Redis lock, cùng lý do với lần chi đầu: phía Payment không có dòng nóng nào, hai unique index đã đủ.
- `Disbursement.retry(id mới, người bấm, giờ)` ở domain từ chối mọi trạng thái khác `FAILED`.

### 4.4 API (`contracts/openapi/payment.yaml`)

**`POST /v1/disbursements/{disbursementId}/retry`**, không có body, scope `claims:approve`.

| Mã | Khi nào |
| --- | --- |
| 201 | Đã có kết quả cuối: `SUCCEEDED`, hoặc lại `FAILED` |
| 202 | Chưa có kết quả: `UNKNOWN` chờ đối soát, hoặc `PROCESSING` khi người khác vừa bấm trước và lệnh của họ đang chạy |
| 403 | Thiếu scope |
| 404 | `DISBURSEMENT_NOT_FOUND` |
| 409 | `CLAIM_ALREADY_PAID`, `PAYOUT_IN_PROGRESS` |

- Gọi lại cho cùng một lệnh thất bại thì nhận lại đúng lệnh chi lại đó, kèm `Idempotent-Replayed: true`.
- `requested_by` lấy từ `sub` của JWT.
- `SecurityConfig` phải có luật riêng cho đường dẫn này. Thiếu nó thì luật cuối `anyRequest().authenticated()` cho **mọi token hợp lệ** chi lại được. Test 403 với token `claims:submit` giữ điều này.
- **`GET /v1/disbursements?claimId=`** trả mọi lần chi, mới nhất trước (hiện `maxItems: 1`), thêm trường `retryOf`. Trang web hiện tại đọc phần tử đầu nên vẫn đúng.

### 4.5 Cảnh báo

- **Gauge `payment.disbursement.failed.unresolved`**: số lệnh `FAILED` chưa có lệnh chi lại, đọc từ DB. Dùng gauge chứ không dùng counter vì nó còn bật cho tới khi có người xử lý, rồi tự tắt, và không mất khi pod khởi động lại.
- **Cảnh báo `ClaimPayoutFailed`**, mức `warning` như `ClaimSubmissionFailed`: gauge lớn hơn 0 trong 1 phút.
- Kèm theo ADR-0018: mục trong `docs/runbook-alerts.md`, ca bật và ca không bật trong `promtool`, một ô trên dashboard *Money flow*, thêm vào `BusinessMetricUnreadable` và `MonitoringContractIT`.
- **Thời gian scrape:** DB treo thì mỗi gauge chờ tối đa 3 giây. Payment từ ba thành bốn gauge, tức 12 giây, vẫn dưới `scrape_timeout` 14 giây nhưng đã sát. `MonitoringContractIT` đang đo đúng giới hạn này. Gauge thứ năm sẽ phải gộp câu truy vấn.

### 4.6 Khi phải chi tay ngoài hệ thống

Có nút "Chi lại" thì xuất hiện một rủi ro mới: nhân viên chuyển tiền tay cho khách, vài ngày sau tài khoản cũ được mở khóa và người khác bấm "Chi lại". Khách nhận hai lần.

Cách chặn, ghi trong runbook: **ghi vào hệ thống trước, chuyển tiền sau**. Người xử lý chạy một câu `INSERT ... SELECT` tạo lệnh `SUCCEEDED`, có `retry_of` là lệnh thất bại và `bank_reference` là số phiếu chi tay, kèm một dòng lịch sử.

- Sau câu đó, hai unique index chặn nút "Chi lại". Nếu có người đã bấm trước thì chính câu SQL bị từ chối, và không được chuyển tay nữa.
- Cảnh báo tự tắt, trang web thấy hồ sơ đã chi kèm số phiếu.
- Không cần thêm cột, endpoint hay code. Một IT chạy đúng câu SQL trong runbook.

### 4.7 Trang web (PR riêng, sau khi frontend mới vào `main`)

Phần này chưa làm ngay vì trang web đang được làm lại ở một nhánh khác.

- Người có `claims:approve` thấy nút **"Chi lại"** ở phần Chi tiền khi lần chi mới nhất là `FAILED`. Bấm thì hỏi lại một lần, nêu số tiền và "vào đúng tài khoản cũ".
- Có lời dẫn theo mã lỗi: `ACCOUNT_BLOCKED` thì chỉ bấm sau khi khách xác nhận đã mở khóa; `ACCOUNT_NOT_FOUND` thì chi lại sẽ lại thất bại, xem runbook.
- Hiện các lần chi trước. Bấm xong thì trang hỏi lại kết quả như lúc chờ lần chi đầu.

Trước khi có nút, người duyệt vẫn gọi được API.

## 5. Các tình huống hỏng

| Tình huống | Điều xảy ra |
| --- | --- |
| Bấm hai lần, hoặc hai người cùng bấm | Một lệnh mới; bên còn lại nhận đúng lệnh đó |
| Mất phản hồi HTTP, người dùng bấm lại | Nhận lại lệnh đã tạo |
| Ngân hàng không trả lời | `UNKNOWN`, không chi lại được; đối soát chốt |
| Pod chết trước hoặc sau khi gọi ngân hàng | Lệnh kẹt `PROCESSING`; đối soát hỏi ngân hàng rồi chốt |
| Kafka giao lại `ClaimApproved` sau khi đã chi lại | Thấy khóa `claim:{claimId}` đã có: không chi |
| Chi lại lại thất bại | Lệnh mới `FAILED`; chi lại tiếp từ lệnh mới đó |

## 6. Tương thích lúc thay pod và quay lui (ADR-0021)

- Code cũ chèn lệnh chi với `retry_of`, `requested_by` là NULL: đạt cả hai `CHECK`.
- Code cũ đối soát theo `id` nên chốt được cả lệnh chi lại. `GET` ở code cũ chỉ thấy lần đầu (`FAILED`): thông tin cũ, không ảnh hưởng tiền.
- Code cũ giữ câu `INSERT` cũ, nên ca hai luồng chèn cùng lúc có thể ném lỗi trùng khóa hoặc deadlock (thấy cả hai khi chạy test). TX1 rollback, Kafka giao lại, lần sau thấy lệnh đã có: chậm hơn, không chi thêm.
- Bảng lệnh chi nhỏ (một dòng cho mỗi hồ sơ được duyệt) nên tạo index thường, không cần `CONCURRENTLY` như bảng `payment`.

## 7. Kiểm chứng

### 7.1 Đã thử trên PostgreSQL 16 (29/12/2026)

Chạy V1-V8 rồi `V11` trên một container tạm, chưa có code Java:

| Thử | Kết quả |
| --- | --- |
| Câu `INSERT` cũ, 10 đến 50 kết nối cùng chèn một hồ sơ | 40-48% số hồ sơ có ít nhất một kết nối nhận lỗi trùng khóa ở index mới. Mỗi hồ sơ vẫn chỉ có một lệnh |
| Câu `INSERT` mới (`ON CONFLICT DO NOTHING`), 40 kết nối | 31.462 lần chèn, không lỗi, 976 hồ sơ có đúng một lệnh |
| 40 kết nối cùng chi lại một lệnh, 200 lần | Đúng một lệnh mới |
| Câu SQL chi tay | Lần đầu một dòng; chạy lại bị từ chối; sau đó chèn lệnh chi lại được 0 dòng |
| Đọc số lệnh thất bại chưa xử lý, 200.000 lệnh | 1,4 ms |
| Đọc mọi lần chi của một hồ sơ, 200.000 lệnh | 36 ms khi chưa có index theo `claim_id`, 0,3 ms khi có. Vì vậy thêm `ix_disbursement_claim` |

### 7.2 Test sẽ viết

| Mức | Nội dung |
| --- | --- |
| Unit | `Disbursement.retry` chỉ nhận `FAILED`; service trả lệnh đã có, không gọi ngân hàng lần hai; 409 theo từng trạng thái |
| IT đồng thời | 50 luồng cùng chi lại một lệnh → một lệnh mới, số dư tăng đúng một lần, ngân hàng nhận đúng một lệnh ghi có |
| IT đồng thời | `ClaimApproved` giao lặp cùng lúc vẫn không ném lỗi khi đã có index mới |
| IT lỗi | Ngân hàng mất phản hồi → `UNKNOWN` → chi lại bị 409 → đối soát chốt `SUCCEEDED`, số dư tăng một lần |
| IT ràng buộc | DB từ chối lệnh thứ hai còn hiệu lực; câu `INSERT` của code cũ vẫn chạy; câu SQL chi tay trong runbook chặn được nút |
| IT API | 401, 403 (token `claims:submit`), 404, 409, 201, `Idempotent-Replayed` |
| Giám sát | `promtool`, `MonitoringContractIT` |
| e2e | Tài khoản khóa → `FAILED` → mở khóa → chi lại qua HTTP → `SUCCEEDED`, kiểm cả bút toán ngân hàng |

Bỏ thử từng unique index để chắc test tương ứng đỏ.

**Chia PR:** PR 1 là Payment, cảnh báo, ADR-0023 và tài liệu. PR 2 là nút trên trang web, sau khi frontend mới đã vào `main`.

Tài liệu cần sửa ở PR 1: `docs/adr/README.md`, OpenAPI (cả câu mở đầu "mọi lệnh tạo giao dịch bắt buộc `Idempotency-Key`"), `docs/architecture.md`, `docs/database-schema.md`, runbook, README gốc và README Payment (tiếng Anh), `CLAUDE.md` gốc (số migration tiếp theo, mục 8.1) và `CLAUDE.md` của Payment, Javadoc đang ghi "mỗi claim tối đa một lệnh chi".

## 8. Điểm Thien đã duyệt (29/12/2026)

1. **Endpoint này không nhận `Idempotency-Key`: ngoại lệ với quy tắc trong `CLAUDE.md`.** `id` của lệnh thất bại nằm sẵn trong đường dẫn và đã là khóa. Nó chặn được cả hai người khác nhau cùng bấm, điều mà khóa do từng client sinh không làm được.
   - *Nếu giữ header:* làm như ADR-0013, dùng thêm bảng `idempotency_key` và lease 30 giây. API đồng nhất hơn, nhưng phải mở rộng phần lưu response (đang chỉ dành cho payment) mà không an toàn hơn.
   - `CLAUDE.md` và OpenAPI ghi rõ ngoại lệ và lý do.
2. **Người có quyền duyệt hồ sơ được bấm chi lại** (*Claude chọn*), kể cả chính người đã duyệt, vì họ không đổi được số tiền hay nơi nhận. Luật bốn mắt (ADR-0022) vẫn nguyên: chi lại không quyết định gì mới, chỉ làm nốt quyết định mà hai người đã đưa ra. Tách vai trò riêng thì an toàn hơn về phân quyền nhưng thêm role ở Keycloak và một tài khoản demo.
3. **Chi tay thì ghi nhận bằng câu SQL trong runbook** (*Claude chọn*), không làm màn hình riêng.

## 9. Ghi chú phỏng vấn

- **Vì sao chi lại mà không sợ chi hai lần?** Chỉ chi lại khi chắc chắn tiền chưa đi, và database chỉ cho mỗi hồ sơ một lệnh chưa thất bại. Trường hợp chưa rõ thì hỏi ngân hàng, không gửi lại.
- **Vì sao tạo lệnh mới thay vì gửi lại lệnh cũ?** Ngân hàng nhận diện lệnh theo mã. Gửi lại mã cũ chỉ nhận lại câu trả lời cũ, còn mã mới thì cần ràng buộc ở database để chỉ có một mã mới.
- **Rủi ro nào chính tính năng này tạo ra?** Người chuyển tiền tay và người bấm nút không biết nhau. Vì vậy phải ghi vào hệ thống trước rồi mới chuyển tay.
