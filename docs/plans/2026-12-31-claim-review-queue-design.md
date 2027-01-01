# Hàng chờ duyệt hồ sơ bồi thường

- **Ngày:** 31/12/2026
- **Trạng thái:** Thien chọn hướng A và duyệt thiết kế ngày 31/12/2026. Kế hoạch: [2026-12-31-claim-review-queue-plan.md](2026-12-31-claim-review-queue-plan.md).
- **Service:** Policy (API, một index), Gateway (một màn hình). AI Service và Payment không đổi.
- **Phụ thuộc:** trang hồ sơ mới (PR 68) phải vào `main` trước khi viết phần trang web.

## 1. Vấn đề

Hồ sơ `AWAITING_REVIEW` cần một người khác người nộp quyết định (ADR-0022), nhưng người đó không có cách nào biết là có hồ sơ đang chờ:

- Policy chỉ có `GET /v1/claims/{claimId}`. Phải biết mã mới mở được.
- "Hồ sơ gần đây" nằm trong `localStorage` của trình duyệt đã nộp. Người duyệt ngồi máy khác thấy danh sách trống.
- Số liệu `policy.claim_submission.oldest.open.age` cố ý không tính hồ sơ chờ người, vì đó không phải hệ thống bị kẹt. Vậy hồ sơ bị quên không làm gì báo lên cả.

**Xong nghĩa là:** `reviewer` đăng nhập ở một trình duyệt sạch, thấy hồ sơ `officer` vừa nộp, mở, quyết định, rồi sang hồ sơ kế tiếp mà không gõ mã nào.

## 2. Các hướng đã cân nhắc

| Hướng | Đánh đổi | |
| --- | --- | --- |
| **A. Hàng chờ cho người duyệt** | Hai người có thể cùng đọc một hồ sơ. Tiền vẫn an toàn: người quyết định sau nhận `409 CLAIM_NOT_AWAITING_REVIEW` | **Chọn** |
| B. Tra cứu mọi hồ sơ, lọc và phân trang | Người nộp xem được hồ sơ của người khác hàng loạt, nên phải thiết kế thêm luật ai xem được gì | Để sau. API của A mở rộng được thành B |
| C. A thêm nút "Nhận" giữ hồ sơ 15 phút | Thêm cột, thêm hết hạn và nhả chỗ, mà tiền không an toàn hơn | Chỉ đáng làm khi nhiều người duyệt cùng lúc |

## 3. Không làm

- Lọc, tìm kiếm, phân trang, xem lại hồ sơ đã xong.
- Giữ chỗ, giao việc, thông báo đẩy.
- Cảnh báo "hồ sơ chờ người quá lâu". Ngưỡng phụ thuộc cam kết và giờ làm việc của phòng bồi thường, code không tự đoán được.
- Đổi quyền của `GET /v1/claims/{claimId}`: vẫn như hiện tại.

## 4. API

`GET /v1/claims?status=AWAITING_REVIEW`

```json
{
  "total": 4,
  "decidable": 3,
  "items": [
    {
      "claimId": "CLM-2026-7B3C7BF41FDC",
      "status": "AWAITING_REVIEW",
      "benefit": "OUTPATIENT",
      "eventDate": "2026-11-12",
      "submittedBy": "5d1f0c7e-…",
      "createdAt": "2026-12-31T04:28:22Z",
      "behaviorStatus": "PROVIDED",
      "invoice": { "check": "VERIFIED", "duplicateOfClaimId": null },
      "assessment": {
        "decision": "MANUAL_REVIEW",
        "claimedAmount": { "amount": "1200000.00", "currency": "VND" },
        "coveredAmount": { "amount": "1200000.00", "currency": "VND" },
        "approvedAmount": { "amount": "960000.00", "currency": "VND" },
        "fraudScore": 30,
        "citedClauses": ["SK-4.3"],
        "signals": ["PROMPT_INJECTION"]
      }
    }
  ]
}
```

- **Thứ tự:** hồ sơ người khác nộp trước, rồi tới hồ sơ của chính người gọi; trong mỗi nhóm, nộp sớm nhất trước. Không xếp theo điểm nghi ngờ, vì hồ sơ điểm thấp sẽ bị hồ sơ mới đẩy xuống mãi.
- **`total`** là mọi hồ sơ đang chờ. **`decidable`** là số hồ sơ người gọi được quyết định, tức trừ hồ sơ họ tự nộp.
- **Tối đa 50 hồ sơ**, cố định ở máy chủ, không có tham số `limit`. Quyết định xong thì hồ sơ sau tự lên, nên không cần trang thứ hai.
- **Tên trường giống `GET /v1/claims/{claimId}`**, để trang dùng đúng một bộ luật cho cả hai nơi (mục 7.2). Khác một chỗ: `signals` là danh sách mã, thay cho báo cáo AI đầy đủ.
- **`assessment` là `null` khi báo cáo đã lưu không đọc được** (thêm sau khi rà soát PR 1). Một báo cáo hỏng không được che hồ sơ của mọi người khác: dòng đó vẫn có trong danh sách, log nêu mã hồ sơ. Có thể gặp sau khi quay lui, khi bản mới đã lưu một giá trị bản cũ chưa biết.
- **Không trả:** báo cáo AI, câu chữ trên hóa đơn, thư gửi khách, mã hợp đồng, dấu vân tay hóa đơn, khóa idempotency. Test so đúng tập tên trường, nên thêm trường là phải sửa test có chủ ý.

| Trường hợp | Trả lời |
| --- | --- |
| Thiếu `status` | `400 MISSING_REQUIRED_INPUT` (mã sẵn có của service; endpoint này tự trả, vì bộ xử lý lỗi chung chỉ dùng mã đó khi thiếu header) |
| `status` khác `AWAITING_REVIEW` | `400 INVALID_STATUS` (mã mới) |
| Không có token, hoặc token hỏng | `401` |
| Không có `claims:approve` | `403` |
| Không có hồ sơ nào | `200`, `items` rỗng |

## 5. Quyền

Chỉ `claims:approve`. Người nộp không cần danh sách này, và mở cho họ là mở việc xem hàng loạt hồ sơ người khác.

Có một bẫy ở `SecurityConfig`: luật hiện có khớp `/v1/claims/*`, không khớp `/v1/claims`. Thêm endpoint mà quên luật thì nó rơi vào `anyRequest().authenticated()`, và mọi token hợp lệ đều đọc được danh sách.

Luật mới đứng sau luật của `POST /v1/claims` và **không ghi phương thức**: Spring tự trả lời `HEAD` bằng hàm xử lý `GET`, nên luật chỉ ghi `GET` sẽ để lọt `HEAD`. Test gọi cả `GET` lẫn `HEAD` bằng token chỉ có `claims:submit`.

## 6. Database

`V9__claim_review_queue_index.sql`:

```sql
CREATE INDEX ix_claim_submission_awaiting ON policy.claim_submission (created_at, id)
    WHERE status = 'AWAITING_REVIEW';
```

Đo ngày 31/12/2026 trên PostgreSQL 16 với 102.002 hồ sơ (216 MB), chép từ báo cáo AI thật, trong đó 2.000 hồ sơ đang chờ:

| | Không có index | Có index |
| --- | --- | --- |
| Số trang 8 KB phải đọc | khoảng 25.500 | 514 |
| Thời gian (một lần chạy) | 216 ms | 60 ms |

- Index một phần nặng 96 kB, vì hồ sơ đã xong không nằm trong đó.
- Index chỉ giúp tìm đúng hồ sơ đang chờ, không thay được bước sắp xếp: hồ sơ của chính người gọi phải xuống cuối, và đếm tổng thì phải đọc hết hàng chờ. Chi phí tăng theo số hồ sơ **đang chờ**, không theo số hồ sơ đã có.
- Bảng trên đo với phép nối bảng. Bản dùng trong code tra hóa đơn trùng bằng truy vấn con, chỉ cho 50 dòng trả về: 617 trang, 37 ms với cùng 2.000 hồ sơ đang chờ (đo khi lập kế hoạch).
- Tạo index mất 62 ms ở cỡ bảng này. Dùng `CREATE INDEX` thường: chặn ghi trong chừng đó thời gian là chấp nhận được. `CONCURRENTLY` buộc đổi cách Flyway khóa ở Policy, chưa đáng.
- V9 chỉ thêm index nên bản code liền trước chạy bình thường (ADR-0021).

**Một câu lệnh cho cả danh sách lẫn hai con số** (`count(*) OVER ()`), nên số đếm và danh sách luôn cùng một thời điểm. Hóa đơn trùng được tra ở `policy.claim` lúc đọc, như `GET /{claimId}`, vì một hóa đơn có thể được duyệt ở hồ sơ khác **sau khi** hồ sơ này vào hàng chờ.

**Hồ sơ tự duyệt không bao giờ lọt vào danh sách.** Policy lưu báo cáo và tự duyệt trong cùng một transaction, nên không ai đọc được trạng thái ở giữa.

`ClaimAssessmentJson` vẫn là chỗ duy nhất hiểu JSON của AI: nó đọc thêm danh sách mã tín hiệu, SQL không tự bóc JSON.

## 7. Trang web

### 7.1. Điều hướng

| Địa chỉ | Người duyệt | Người nộp |
| --- | --- | --- |
| trống (vừa đăng nhập) | Chờ duyệt | Nộp hồ sơ |
| `#duyet` | Chờ duyệt | Nộp hồ sơ, kèm thông báo tài khoản không có quyền duyệt |
| `#nop`, `#CLM-…` | như hiện tại | như hiện tại |

Mục "Chờ duyệt (3)" chỉ hiện với người duyệt. Con số là `decidable`.

### 7.2. Một dòng nói gì

```
Nộp hồ sơ   Chờ duyệt (3)

3 hồ sơ chờ bạn duyệt
Hồ sơ lâu nhất nộp 2 giờ 14 phút trước.

960.000 ₫             Hóa đơn có câu ra lệnh cho AI            2 giờ 14 phút trước
hóa đơn 1.200.000     Khám ngoại trú ngày 12/11/2026, điểm nghi ngờ 30

Chỉ được từ chối      Mức nghi ngờ gian lận là 70              48 phút trước
hóa đơn 12.500.000    Điều trị nội trú ngày 11/10/2026, điểm nghi ngờ 70

Bạn nộp, chờ người khác duyệt
2.400.000 ₫           Chưa xác nhận được hóa đơn điện tử       20 phút trước
hóa đơn 3.000.000     Khám ngoại trú ngày 20/12/2026, điểm nghi ngờ 10
```

(Số liệu minh họa, trừ dòng đầu là ca E3.)

| Hồ sơ | Cột tiền | Lý do |
| --- | --- | --- |
| Duyệt được, AI có đề xuất | Số đề xuất | Vì sao không được tự duyệt |
| Duyệt được, AI không đề xuất | "Cần nhập số tiền", tối đa bao nhiêu | Vì sao không được tự duyệt |
| Điểm từ 60 | "Chỉ được từ chối" | Mức nghi ngờ gian lận |
| Hóa đơn đã được duyệt chi ở hồ sơ khác | "Chỉ được từ chối" | Mã hồ sơ kia |
| Báo cáo thiếu căn cứ | "Chỉ được từ chối" | Chưa đủ căn cứ để chi |
| Báo cáo không đọc được (`assessment` là `null`) | "Chưa có số" | Không đọc được báo cáo thẩm định, cần báo bộ phận kỹ thuật |

Danh sách và trang hồ sơ **dùng chung hàm** `reviewOf` và `whyReview` của `claim-view.js` (có từ PR 68, hiện chưa export). Hai bản luật riêng thì sớm muộn danh sách nói "duyệt được" còn hồ sơ nói "chỉ được từ chối". Test lấy từng hồ sơ mẫu, rút gọn thành một dòng danh sách, rồi so kết quả hai nơi.

Phần dựng câu chữ nằm ở module mới `queue-view.js` (hàm thuần, có test). `app.js` chỉ dựng DOM.

### 7.3. Tự cập nhật

- Hỏi lại mỗi 10 giây khi đang mở màn này. Thẻ trình duyệt bị ẩn thì ngừng hỏi, hiện lại thì hỏi ngay.
- Vẽ lại không được làm mất vị trí bàn phím: đang đứng ở hồ sơ nào thì vẫn ở hồ sơ đó. Nếu hồ sơ đó vừa rời danh sách thì chuyển về tiêu đề.
- Mất mạng hay Policy lỗi: giữ danh sách cũ, báo là chưa cập nhật được. Nộp hồ sơ và mở theo mã vẫn dùng được.
- Hơn 50 hồ sơ: ghi "Đang hiện 50 hồ sơ nộp sớm nhất". Không có hồ sơ: "Không có hồ sơ nào chờ bạn duyệt."

### 7.4. Sang hồ sơ kế tiếp

Khi người duyệt quyết định xong, cột quyết định có thêm "Còn 2 hồ sơ chờ bạn. Mở hồ sơ kế tiếp". Trường hợp người khác vừa quyết định trước (`409 CLAIM_NOT_AWAITING_REVIEW`) cũng vậy. Hết hồ sơ thì nói rõ là hết. Trang không tự chuyển, vì người duyệt cần thấy tiền của hồ sơ vừa rồi đi tới đâu.

## 8. Điều có thể sai

| Tình huống | Kết quả |
| --- | --- |
| Hai người mở cùng một hồ sơ, cùng bấm duyệt | Policy khóa dòng: một người được, người kia nhận 409. Không đổi so với hiện tại |
| Một hồ sơ có báo cáo không đọc được | Danh sách vẫn đủ dòng; riêng hồ sơ đó mở ra vẫn lỗi như trước, phải sửa dữ liệu |
| Hồ sơ trong danh sách vừa được người khác quyết định | Bấm vào thấy kết quả của hồ sơ; lượt hỏi sau dòng đó biến mất |
| Gateway mới chạy với Policy cũ lúc triển khai | Danh sách báo lỗi, các màn khác bình thường |
| Quay lui Policy về bản trước V9 | Index thừa, vô hại |

## 9. Kiểm chứng

- **Policy, integration test:** thứ tự và hai con số; chỉ có `AWAITING_REVIEW` trong đủ sáu trạng thái; 51 hồ sơ trả 50; hóa đơn được duyệt ở hồ sơ khác sau khi vào hàng chờ; đúng tập tên trường; `GET` và `HEAD` với token thiếu quyền; `status` thiếu hoặc sai.
- **Trang, test JavaScript (chạy trong CI):** sáu loại dòng ở bảng 7.2; danh sách và trang hồ sơ khớp nhau trên mọi hồ sơ mẫu; câu chữ thời gian.
- **Trang, Chromium (chạy ở máy):** ba bề ngang, danh sách rỗng, hơn 50, giữ vị trí bàn phím khi vẽ lại, mất mạng, người nộp mở `#duyet`, đi hết hai hồ sơ liên tiếp chỉ bằng bàn phím.
- **`make e2e`:** ca H5 đổi thành người duyệt tìm hồ sơ qua danh sách thay vì biết trước mã.
- **Chạy thật với AI:** nộp H5 bằng `officer`, mở trình duyệt sạch bằng `reviewer`, duyệt từ danh sách, đối chiếu số tiền ở database.

## 10. Tài liệu phải sửa cùng PR

`contracts/openapi/policy.yaml`; README của Policy và Gateway; `docs/demo/README.md` (người duyệt không cần mã nữa); `docs/database-schema.md`; `CLAUDE.md` gốc và của Policy (migration tiếp theo thành `V10`), `CLAUDE.md` của Gateway. Không cần ADR mới: không quyết định nào thay đổi.

## 11. Ghi chú phỏng vấn

**Hai người duyệt cùng mở một hồ sơ thì sao?**
Danh sách chỉ để đọc nên có thể cũ vài giây. Chỗ quyết định tiền khóa dòng và kiểm lại trạng thái, nên người thứ hai nhận 409. Giữ chỗ chỉ đỡ mất công đọc trùng, không làm tiền an toàn hơn.

**Sao không phân trang?**
Đây là hàng chờ, không phải kho tra cứu: người duyệt luôn xử lý từ hồ sơ cũ nhất, xong thì hồ sơ sau lên. Phân trang chỉ cần khi có tra cứu hồ sơ đã xong.

**Vì sao xếp theo thời gian mà không theo rủi ro?**
Xếp theo rủi ro thì hồ sơ điểm thấp có thể chờ mãi khi hồ sơ mới liên tục chen lên. Điểm vẫn hiện trên từng dòng để người duyệt tự chọn.

## 12. Điều chỉnh sau rà soát PR 2 (31/12/2026)

| Điểm | Thay đổi | Lý do |
| --- | --- | --- |
| Nút Duyệt và Từ chối | Khóa trong một giây đầu, mọi lần nút hiện ra | Bấm đúp một dòng thì cú thứ hai rơi đúng nút vừa hiện, và trang đã gửi một lệnh duyệt chi thật khi thử. Lệnh hợp lệ nên Policy không chặn được. Windows cho đặt khoảng bấm đúp tới 900 ms |
| Mục 7.4, người khác quyết định trước | Lời mời hiện cả khi người duyệt chưa bấm gì, kèm câu "Người khác vừa quyết định hồ sơ này." | Trang hỏi lại hồ sơ mỗi 2 giây, nên phần lớn trường hợp hồ sơ đổi trạng thái trước khi người duyệt kịp bấm và nhận 409 |
| Đang gửi quyết định | Sửa số tiền không mở khóa nút Duyệt | Lỗi có từ trước: gõ vào ô số tiền lúc đang gửi thì gửi được lệnh thứ hai với khóa khác. Policy vẫn chỉ nhận một lệnh |
| Mục 7.3, API lỗi | Câu báo nói rõ danh sách có thể đã cũ; cùng một câu thì không ghi lại | Đúng yêu cầu "báo là chưa cập nhật được", và trình đọc màn hình không đọc lại mỗi 10 giây |

**Vì sao khóa theo thời gian mà không hỏi lại "Bạn có chắc không"?**
Hộp hỏi lại làm mọi quyết định tốn thêm một lần bấm, và người dùng quen tay sẽ bấm qua. Lỗi chỉ xảy ra trong nửa giây sau khi nút hiện, nên chỉ khóa đúng khoảng đó.
