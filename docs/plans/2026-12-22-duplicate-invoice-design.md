# Chống chi trùng hóa đơn: tín hiệu cho AI và ràng buộc ở DB Policy

- **Ngày:** 22/12/2026
- **Trạng thái:** Thien chọn phương án B và **duyệt tài liệu này ngày 22/12/2026**, gồm cả các mục *Claude chọn*.
- **Đầu vào:**
  - [báo cáo demo tuần 10](../evals/2026-12-claim-demo-week10.md), "Điều quan sát được", điểm 8: nộp lại hóa đơn đã chi thì được chi lần nữa;
  - [thiết kế tuần 9](2026-12-18-claim-payout-week9-design.md) (duyệt có khóa), [thiết kế tuần 10](2026-12-21-claim-submission-week10-design.md) (hồ sơ nộp qua web);
  - ADR-0006 (chống trừ trùng), ADR-0010 (Fraud Score), điều khoản SK-6.2 trong [`SK-2026.1.md`](../../mock-data/policy-rules/SK-2026.1.md).

## 1. Ý chính

SK-6.2: "Mỗi hóa đơn chỉ được bồi thường một lần." Hệ thống chưa giữ được điều này. AI đã có tín hiệu `DUP_INVOICE`, nhưng Policy không gửi `history.duplicateOfClaimId`.

Chỉ gửi trường đó thì chưa đủ. `DUP_INVOICE` là 50 điểm, tức `MANUAL_REVIEW`: người duyệt vẫn bấm Duyệt được. Hai hồ sơ chạy song song thì cả hai đều chưa thấy hồ sơ kia được chi.

Vì vậy có hai lớp, mỗi lớp một việc:

| Lớp | Việc | Không làm được gì |
| --- | --- | --- |
| Gửi `duplicateOfClaimId` cho AI | Người duyệt thấy bằng chứng trong báo cáo, có trích SK-6.2 | Không chặn tiền |
| Unique index trên hóa đơn đã duyệt | Chặn tiền ở mọi kênh, mọi pod, mọi hợp đồng | Không giải thích vì sao |

Đây là cùng một ý với ADR-0006: lớp ngoài giúp trải nghiệm, lớp đúng đắn nằm ở DB.

## 2. Mục tiêu, không làm, phản mục tiêu

**Mục tiêu**

- Một hóa đơn có tối đa một claim `APPROVED`, tính trên toàn hệ thống, không phụ thuộc kênh duyệt hay số pod.
- Nộp lại hóa đơn đã duyệt: báo cáo AI có `DUP_INVOICE` kèm mã claim cũ, hồ sơ chờ người duyệt, và chỉ từ chối được.
- Hóa đơn chưa xác minh được không bao giờ tự duyệt.

**Không làm**

- So ảnh gần trùng (`imagePhashSimilarity`). Ca H3 vì vậy đạt 50 điểm, chưa phải 70 như golden.
- Chia một hóa đơn cho nhiều hợp đồng (đồng bảo hiểm). SK-6.2 không cho phép.
- Người duyệt sửa số hóa đơn đọc sai: nộp hồ sơ mới với ảnh rõ hơn.
- Mở lại hóa đơn khi lệnh chi thất bại hẳn. Việc này đi cùng "hoàn hạn mức khi chi thất bại", đã ghi là ngoài phạm vi tuần 9.
- Điền ngược (backfill) cho claim duyệt trước `V7` (mục 7).

**Phản mục tiêu** (chạy được vẫn coi là hỏng)

- Bỏ qua ràng buộc bằng một cờ "duyệt đặc biệt".
- Ghi số hóa đơn hay mã số thuế thô vào DB Policy hoặc log.
- Hồ sơ bị chặn vì trùng nhưng hạn mức vẫn bị trừ.
- Gửi lại một lệnh duyệt đã thành công mà nhận `DUPLICATE_INVOICE` thay vì kết quả cũ.

## 3. Các phương án đã cân nhắc (*Thien chọn: B*)

| | Cách làm | Đánh giá |
| --- | --- | --- |
| A | Policy tra claim đã duyệt rồi gửi `duplicateOfClaimId` | Nhỏ nhất. Còn ba lỗ: người duyệt, hồ sơ chạy song song, API duyệt tuần 9 |
| **B** | A + partial unique index trên hóa đơn đã duyệt | Đúng đắn nằm ở DB như `uq_payment_active_per_installment`. Chọn |
| C | AI tự phát hiện trùng | AI không biết claim nào đã duyệt, kết quả OCR bị dọn sau 7 ngày; AI thành bên quyết định tiền, trái bất biến 7. Loại |

Ba lựa chọn nhỏ hơn bên trong B, đều là *Claude chọn*:

| Câu hỏi | Chọn | Vì sao |
| --- | --- | --- |
| Tuần tự hóa hai hợp đồng khác nhau | `INSERT ... ON CONFLICT DO NOTHING` | Khóa dòng `policy` chỉ có tác dụng trong một hợp đồng. Advisory lock theo hóa đơn cũng được nhưng vẫn cần index, nên thừa |
| Lưu định danh hóa đơn | SHA-256 của bộ ba | Từ 01/7/2025 mã số thuế của hộ kinh doanh (VD garage nhỏ) là số định danh cá nhân của chủ hộ ([TT 86/2024/TT-BTC](https://luatvietnam.vn/thue-phi-le-phi/huong-dan-su-dung-so-dinh-danh-ca-nhan-thay-ma-so-thue-tu-01-7-2025-565-102646-article.html)). Lưu thô là lưu CCCD, trái ADR-0008 (G7). Băm không phải mã hóa: ai có DB vẫn dò được nếu đoán đúng bộ ba, nên cũng không ghi giá trị băm ra log hay API |
| Số file migration | Một file `V7` | Cột mới toàn `NULL` nên index dựng gần như tức thì, không cần `CONCURRENTLY`. Cột và ràng buộc xuất hiện cùng lúc, không có khoảng hở. (Trong lúc trao đổi mình nói `V7` + `V8`; bản này thay thế) |

## 4. Thiết kế

### 4.1 Định danh hóa đơn (`domain.model`, Java thuần)

- **`InvoiceFingerprint`**: SHA-256 dạng hex của `v1|<mã số thuế>|<ký hiệu>|<số hóa đơn>` sau chuẩn hóa. Tiền tố `v1` để đổi luật chuẩn hóa sau này mà không lẫn với giá trị cũ.
- **Chuẩn hóa:** mã số thuế chỉ giữ chữ số (`0319000233-001` → `0319000233001`); ký hiệu và số hóa đơn chỉ giữ chữ và số, viết hoa (nên dấu `|` không lẫn vào được); số hóa đơn bỏ thêm số 0 đứng đầu. Phần nào rỗng sau chuẩn hóa thì không có dấu vân tay.
- **`InvoiceIdentity`** = mức kiểm tra + dấu vân tay:

| `InvoiceCheck` | Khi nào | Dấu vân tay | Tự duyệt |
| --- | --- | --- | --- |
| `VERIFIED` | Đủ bộ ba và AI tra cứu ra `VERIFIED` | Có | Được |
| `UNVERIFIED` | Đủ bộ ba, tra cứu ra kết quả khác (`MISMATCH`, `NOT_FOUND`, `UNAVAILABLE`, `NOT_ELIGIBLE`, giá trị lạ) | Có | Không |
| `MISSING` | Thiếu một phần của bộ ba (phiếu viết tay, ảnh mờ), hoặc AI đã dọn kết quả | Không | Không |

**Vì sao đòi `VERIFIED`:** hiện nay `NOT_FOUND` cho 25 điểm, `UNAVAILABLE` cho 0, đều dưới ngưỡng 30 nên vẫn tự duyệt. OCR đọc sai một chữ số là ra một "hóa đơn khác" và lọt qua kiểm trùng. Tra cứu khớp cả số, ngày và tổng tiền mới chứng minh bộ ba đọc đúng. Cùng nguyên tắc với dữ liệu ngân hàng ở tuần 10: thiếu dữ liệu không bao giờ được coi là sạch.

### 4.2 Dữ liệu (`V7__claim_invoice_fingerprint.sql`)

```sql
ALTER TABLE policy.claim ADD COLUMN invoice_fingerprint CHAR(64);

-- Một hóa đơn tối đa một claim được duyệt. REJECTED không chiếm hóa đơn; NULL không đụng nhau.
CREATE UNIQUE INDEX uq_claim_approved_per_invoice
    ON policy.claim (invoice_fingerprint) WHERE status = 'APPROVED';

-- Tự duyệt thì phải kiểm được hóa đơn. NOT VALID: chỉ áp cho dòng mới, dòng trước V7 không có dấu vân tay.
ALTER TABLE policy.claim ADD CONSTRAINT ck_claim_auto_has_invoice
    CHECK (approved_by <> 'system:auto' OR invoice_fingerprint IS NOT NULL) NOT VALID;

ALTER TABLE policy.claim_submission
    ADD COLUMN invoice_check VARCHAR(20) CHECK (invoice_check IN ('VERIFIED','UNVERIFIED','MISSING')),
    ADD COLUMN invoice_fingerprint CHAR(64),
    -- coalesce: so sánh với NULL ra NULL, mà CHECK coi NULL là đạt
    ADD CONSTRAINT ck_claim_submission_invoice
        CHECK ((coalesce(invoice_check, 'MISSING') <> 'MISSING') = (invoice_fingerprint IS NOT NULL));
```

`invoice_check` là `NULL` khi chưa OCR xong và ở hồ sơ có trước `V7`.

### 4.3 Job xử lý hồ sơ (`ProcessClaimSubmissionsService`)

1. `InvoiceOcrPort.OcrJobState.Succeeded` mang thêm `InvoiceIdentity`. `AiServiceClient.state` đọc `result.extraction.{seller_tax_code, invoice_symbol, invoice_no}` và `result.verification.status`. Policy vẫn không lưu JSON OCR.
2. Đọc xong thì gắn vào hồ sơ, và mọi lần lưu sau đó (kể cả hẹn lại, lỗi) ghi hai cột mới. Hồ sơ `ASSESSING` mà chưa có `invoice_check` (có từ trước `V7`) thì hỏi lại job OCR một lần.
3. Trước khi gọi `assess`, ngoài transaction: có dấu vân tay thì tìm claim `APPROVED` cùng dấu vân tay, gửi `history.duplicateOfClaimId`. Áp dụng cả cho `UNVERIFIED`.
4. `assessKey` thêm mã claim trùng vào phần băm, **chỉ khi có**. Hồ sơ không trùng giữ nguyên khóa cũ nên lượt thử lại vẫn nhận bản AI đã lưu.
5. `Assessment.route` nhận thêm `InvoiceCheck`: `AUTO_APPROVE` đòi `VERIFIED`, còn lại `REVIEW`. AI `REJECT` vẫn từ chối như cũ.

AI Service không đổi dòng code nào: `duplicateOfClaimId` đã có trong hợp đồng và trong `fraud.py`.

### 4.4 Lõi quyết định tiền (`ClaimDecisionCore`)

`ApproveClaimCommand` có thêm dấu vân tay (có thể `null`). Thứ tự trong transaction, phần **in đậm** là mới:

1. Khóa dòng `policy`.
2. Tìm lại theo `claimId` và khóa idempotency. Phải đứng trước bước 4, nếu không gửi lại một lệnh đã thành công sẽ bị báo trùng với chính nó.
3. Kiểm hợp đồng, ngày sự kiện, quyền lợi, đơn vị tiền.
4. **Có dấu vân tay và đã có claim `APPROVED` dùng nó → `Refused(DUPLICATE_INVOICE)`.**
5. Đọc hạn mức (mở dòng nếu chưa có), tính `approved` và hạn mức còn lại. **Chưa `UPDATE claim_limit`.**
6. **`INSERT claim ... ON CONFLICT (invoice_fingerprint) WHERE status = 'APPROVED' DO NOTHING`. Ra 0 dòng → `Refused(DUPLICATE_INVOICE)`.**
7. `UPDATE claim_limit`, ghi outbox `ClaimApproved`.

- **Bước 4 và 6 không thừa nhau:** bước 4 trả lời nhanh cho trường hợp thường gặp; bước 6 bắt cuộc đua giữa hai hợp đồng.
- **Vì sao trừ hạn mức sau `INSERT`:** bên thua nhận 0 dòng khi chưa trừ gì, nên không phải rollback. Transaction của nó còn phải lưu báo cáo thẩm định.
- **Thứ tự khóa:** thêm một chỗ chờ duy nhất, ở index, chờ transaction đang giữ cùng hóa đơn. Mỗi transaction chỉ ghi một claim, và bên đang giữ không chờ gì của bên kia, nên không có vòng chờ. Khóa `policy` vẫn đứng trước `claim_limit`.

Ba đường gọi lõi nhận `DUPLICATE_INVOICE` như sau:

| Đường | Kết quả |
| --- | --- |
| Job tự duyệt (thua cuộc đua sau khi đã thẩm định) | Hồ sơ ở lại `AWAITING_REVIEW`, log WARN: đúng nhánh `Refused` hiện có |
| `POST /v1/claims/{id}/review` | 422 `DUPLICATE_INVOICE`, hồ sơ vẫn `AWAITING_REVIEW` để người duyệt từ chối |
| `POST /v1/claims/{id}/approval` | 422 `DUPLICATE_INVOICE`, không ghi gì |

Không tự động từ chối hồ sơ trùng: từ chối quyền lợi của khách là việc của người.

### 4.5 API (`contracts/openapi/policy.yaml`)

- **`GET /v1/claims/{claimId}`** thêm `invoice: { check, duplicateOfClaimId }`, `null` khi chưa OCR xong. `duplicateOfClaimId` tra tại thời điểm đọc và loại chính hồ sơ đó, không lưu thành cột. Nhờ vậy hồ sơ thua cuộc đua cũng hiện đúng lý do, dù báo cáo AI của nó không có `DUP_INVOICE`.
- **`POST .../review`**, **`POST .../approval`**: thêm mã 422 `DUPLICATE_INVOICE`; `detail` nêu mã claim đã dùng hóa đơn.
- **`POST .../approval`**: thêm trường **bắt buộc** `invoice: { sellerTaxCode, symbol, number }`. Thiếu, hoặc rỗng sau chuẩn hóa, thì 400. Dấu vân tay vào `request_hash`.
  - Thay đổi này phá vỡ hợp đồng, nhưng trong repo chỉ có test gọi endpoint này. Để tùy chọn thì người có `claims:approve` gọi thẳng qua Gateway là vượt được kiểm trùng.
  - Policy tin bộ ba do bên gọi gửi, như đang tin `fraudScore`. Hồ sơ không có hóa đơn điện tử phải đi đường nộp qua web.

### 4.6 Trang web (Gateway)

- Thẻ OCR hiện mức kiểm tra hóa đơn.
- Có `duplicateOfClaimId`: khóa nút Duyệt, hiện "Hóa đơn đã được duyệt ở hồ sơ CLM-…, chỉ được từ chối (SK-6.2)", mã hồ sơ bấm mở được.
- `MISSING`: cảnh báo "Không đọc được định danh hóa đơn, hệ thống không kiểm được trùng".

## 5. Demo và dữ liệu giả lập

- **E2 cần hóa đơn thứ hai.** Nút "Nộp đồng thời 2 hồ sơ" đang gửi cùng một ảnh hai lần, nên hồ sơ thứ hai sẽ bị chặn vì trùng hóa đơn chứ không phải vì hết hạn mức.
  - Thêm bộ `--set demo` cho `evals.datagen`: sáu ca demo cộng `E2B` (nội trú, khác số hóa đơn), kèm sổ hóa đơn điện tử chung. **Không thêm vào bộ golden**: nhiều test và số đo OCR đang dựa trên đúng 12 ca.
  - Ô chọn ảnh nhận tối đa hai file. Hai file thì mỗi hồ sơ một ảnh (demo hạn mức); một file thì cả hai dùng chung (demo trùng hóa đơn). Nút nộp một hồ sơ chỉ nhận một file.
- **Nộp lại H1 thành demo chống trùng**: ảnh đã đọc nên chỉ còn bước thẩm định. Bỏ câu "Do not submit again" trong runbook.
- **`EINVOICE_REGISTRY_PATH` thành bắt buộc cho demo.** Thiếu sổ thì mọi hóa đơn là `UNAVAILABLE` và H1 không tự duyệt nữa. Runbook đã đặt biến này; cần ghi rõ hậu quả.

## 6. Kiểm chứng

**Đã thử ngày 22/12/2026** trên PostgreSQL 16 trong container tạm, với V1-V6 thật và V7 ở mục 4.2:

- Bên thua chờ bên thắng commit rồi nhận 0 dòng, đọc thấy claim thắng, transaction vẫn dùng tiếp được. Bên giữ rollback thì bên chờ chèn được.
- 50 phiên trên hai hợp đồng, cùng một hóa đơn: đúng một dòng `APPROVED`.
- `REJECTED` không chiếm hóa đơn. V7 chạy được khi đã có claim tự duyệt cũ không có dấu vân tay; claim tự duyệt mới thiếu dấu vân tay bị `CHECK` chặn.

**Test phải có khi hiện thực**

| Loại | Test |
| --- | --- |
| Unit | Chuẩn hóa (khoảng trắng, chữ thường, gạch nối, số 0 đầu, phần rỗng); bảng `InvoiceCheck`; `route` với ba mức; `assessKey` không đổi khi không trùng; hẹn lại không làm mất `InvoiceIdentity`; gửi lại lệnh đã duyệt trả kết quả cũ |
| IT Policy | **50 luồng cùng hóa đơn trên hai hợp đồng → đúng 1 `APPROVED`, 1 `ClaimApproved`, hạn mức của bên thua không đổi**; claim `LIMIT_EXHAUSTED` không chiếm hóa đơn; body `assess` có `duplicateOfClaimId`; trùng → người duyệt nhận 422; `NOT_FOUND`/`UNAVAILABLE` không tự duyệt; `approval` thiếu `invoice` → 400 |
| e2e | H1 đã chi, nộp lại bằng ảnh khác của cùng hóa đơn → chờ duyệt → duyệt bị 422 → ngân hàng ghi có đúng một lần. Hai hợp đồng nộp cùng hóa đơn qua hai pod → đúng một lần ghi có |

**Sửa kèm hai stub test.** `ServiceStubs` và `E2eAiStub` đang trả OCR dưới khóa `result.invoice`; hợp đồng và AI thật dùng `result.extraction`. Chưa ai thấy vì Policy chưa đọc phần này. Stub phải trả đúng hợp đồng, và mặc định mỗi ảnh một số hóa đơn riêng để các test cũ không đụng nhau. `ClaimApprovalApiIT` ca E2 cần hai hóa đơn cho hai claim.

## 7. Giới hạn còn lại

- **Hóa đơn `MISSING` do người duyệt chấp thuận** không được DB bảo vệ: không có gì để so. Loại này không bao giờ tự duyệt.
- **Hóa đơn thật có thể bị chặn oan, và không có đường gỡ trên giao diện.** Nếu người duyệt chấp thuận một hồ sơ `UNVERIFIED` mà OCR đọc nhầm thành số của hóa đơn khác, hóa đơn thật mang số đó về sau bị từ chối. Cần cả hai sai cùng lúc nên hiếm. *Claude chọn* không làm nút bỏ qua: gỡ bằng sửa dữ liệu có kiểm soát, vì một nút như vậy mở lại đúng lỗ đang vá.
- **Claim duyệt trước `V7`, và hồ sơ đã chờ người duyệt từ trước `V7`,** không có dấu vân tay, nên hóa đơn của chúng nộp lại vẫn lọt. DB demo thì tạo lại. Production sẽ cần một lần điền ngược từ job OCR trong 7 ngày AI còn giữ kết quả.
- **Lúc triển khai cuốn chiếu,** pod bản cũ chưa biết cột mới. Tự duyệt ở pod cũ bị `CHECK` chặn, rollback, hết hạn giữ thì pod mới nhận lại. Người duyệt đi qua pod cũ thì claim không có dấu vân tay: tạm dừng duyệt trong vài phút đó.
- **Bộ ba đọc sai mà người duyệt vẫn chấp thuận** (`UNVERIFIED`): lần nộp sau đọc đúng sẽ là một hóa đơn khác. Trang web hiện mức kiểm tra để người duyệt đối chiếu ảnh.
- **Hợp đồng xe:** `XE-2026.1` chưa có điều khoản tương đương SK-6.2, nên báo cáo xe có `DUP_INVOICE` nhưng không trích điều khoản. Ràng buộc vẫn áp cho cả xe (*Claude chọn*: bồi thường không vượt thiệt hại thật).
- **Mã số thuế 12 số** của hộ kinh doanh đang bị AI báo `INVALID_TAX_CODE_FORMAT` (chỉ nhận 10 hoặc 10-3 số). Không ảnh hưởng thiết kế này, ghi lại để xử lý riêng.

## 8. Chia PR

| PR | Nội dung |
| --- | --- |
| 1. `feat/policy-duplicate-invoice` | V7, domain, job, lõi, API, hiển thị trên trang web, stub, IT, e2e. ADR-0017 "Một hóa đơn chỉ được chi một lần, ràng buộc ở DB". Cập nhật `policy.yaml`, `database-schema.md`, `claim-mock-data.md`, README và `CLAUDE.md` liên quan (migration tiếp theo của Policy là `V8`), ghi chú "đã sửa" ở điểm 8 báo cáo demo |
| 2. `chore/demo-second-e2-invoice` | `--set demo`, hóa đơn `E2B`, ô chọn hai ảnh, runbook |

PR 1 đứng một mình được. Giữa hai PR, nút nộp hai hồ sơ E2 chỉ trình diễn được chống trùng.

## 9. Để lại cho người hiện thực

Tên method của port, cách chia class trong `domain.model`, cách `InMemoryPolicyStore` giả lập unique index, vị trí chính xác trên trang web, câu chữ thông báo.

## 10. Ghi chú phỏng vấn

- **Đã có Fraud Score, sao còn cần unique index?** Fraud Score là lời khuyên và được tính trước khi duyệt. Index là luật, được kiểm đúng lúc ghi tiền.
- **Sao khóa hợp đồng không đủ?** Hai hợp đồng khác nhau là hai dòng khóa khác nhau. Thứ chung duy nhất giữa hai hồ sơ là hóa đơn, nên ràng buộc phải nằm trên hóa đơn.
- **OCR đọc sai số hóa đơn thì sao?** Chỉ hóa đơn tra cứu khớp mới được tự duyệt; còn lại có người nhìn ảnh.
