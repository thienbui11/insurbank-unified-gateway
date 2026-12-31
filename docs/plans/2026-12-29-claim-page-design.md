# Trang hồ sơ bồi thường: thấy được tiền đi đâu và vì sao

- **Ngày:** 29/12/2026
- **Trạng thái:** Thien chọn phạm vi "trang hồ sơ trước" và duyệt bản thiết kế này ngày 29/12/2026, gồm việc tải 6 tệp phông ở mục 8.
- **Kế hoạch:** [2026-12-29-claim-page-plan.md](2026-12-29-claim-page-plan.md)
- **Phạm vi:** `services/api-gateway/src/main/resources/static`, test của nó, README liên quan. Không đổi API của service nào khác. `/api/me` của Gateway thêm một trường, xem mục 14.

## 1. Vấn đề

Trang hiện tại đủ dữ liệu nhưng người xem phải tự ghép:

- Sáu thẻ trắng giống nhau, nhiều thẻ rỗng trong lúc chờ. JSON của OCR chiếm chỗ lớn nhất.
- Mã thô (`MANUAL_REVIEW`, `PROMPT_INJECTION`), UUID, "Đã chờ 49543 giây".
- Câu hỏi quan trọng nhất của người duyệt, "vì sao là 960.000 mà không phải 1.200.000", nằm rải ở ba thẻ.
- Nhãn ô số tiền ghi "chỉ được hạ so với đề xuất", trong khi luật thật (`Assessment.checkReviewApproval`) cho duyệt tới `coveredAmount`.

Ai dùng: Thien khi demo cho người phỏng vấn; người nộp (`officer`); người duyệt (`reviewer`).

## 2. Mục tiêu và giới hạn

1. Mở một hồ sơ, đọc một câu là biết nó đang ở đâu và ai phải làm gì.
2. Thấy số tiền bị trừ ở bước nào, bao nhiêu, theo điều khoản nào, không phải đọc JSON.
3. Người duyệt có đủ căn cứ và nút bấm trên cùng một màn hình.
4. Giữ nguyên mọi quy tắc an toàn hiện có (mục 7).

Không làm: trang tổng quan toàn hệ thống (cần API liệt kê ở Policy và Payment), nút "Chi lại" (PR riêng, sau khi trang này vào `main`), giao diện tối, tiếng Anh, framework.

## 3. Các phương án

- **A. Làm lại trang hồ sơ bằng HTML/CSS/JS thuần (đã chọn).** Không cần API mới, đúng phần Thien demo. Đổi lại vẫn chưa có cái nhìn toàn hệ thống.
- **B. A cộng trang tổng quan.** Phải thêm API liệt kê và quyền xem ở hai service trước. Để sau.
- **C. Viết lại bằng React/Vue.** Thêm bước build, dependency và một thứ phải bảo trì cho hai màn hình. Vị trí ứng tuyển là backend và AI, không đáng.

## 4. Ý chính: dải tiền

Số tiền trên hóa đơn được vẽ thành **40 sợi mảnh** kiểu hoa văn bảo an trên tiền giấy, chạy từ trái sang phải qua năm mốc:

```
Hóa đơn        Đọc ảnh        Thẩm định                 Chốt tiền      Khách nhận
≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋≋│· · · · · · · · ·
1.200.000      4 dòng          ╲__ −240.000             Chờ bạn        chưa có
               cộng khớp tổng      khách tự trả 20%
```

- Khoản bị trừ là số sợi tách ra khỏi dải ở đúng bước đó. Dải dừng ở bước hiện tại.
- Dải chỉ chuyển động khi hệ thống đang làm việc. Chờ người duyệt thì đứng yên.
- Duyệt xong, trang cuộn lên và dải chạy nốt vào "Khách nhận". Đây là hoạt cảnh lớn duy nhất.
- Kiểu đan sinh từ mã hồ sơ, nên mỗi hồ sơ một hoa văn.

**Dải không phải nguồn thông tin duy nhất.** Mọi con số có chữ thật ngay bên dưới; canvas ẩn với trình đọc màn hình. Người bật "giảm chuyển động" thấy dải ở trạng thái cuối.

**Nhẹ khi chờ.** Đọc một ảnh mất khoảng 10 phút và AI chạy trên CPU của chính máy đó. Bản nháp đầu vẽ lại cả dải liên tục, tốn khoảng 72% một nhân CPU. Bản sau giữ sợi đứng yên, chỉ vẽ lại chín chấm sáng 20 lần mỗi giây: khoảng 5%. Cả hai số đo bằng Chromium không có GPU trên máy Thien. Tab bị ẩn thì trình duyệt tự dừng vẽ.

## 5. Tiền trên dải lấy từ đâu

Trang **không tính lại luật bảo hiểm**. Nó chỉ trừ các số API đã trả về:

| Khoản tách ra | Công thức | Mốc | Tên khoản |
| --- | --- | --- | --- |
| Hồ sơ bị loại trừ | Toàn bộ `claimed` khi đề xuất là `REJECT` | Thẩm định | Lý do đầu tiên của báo cáo (VD nồng độ cồn, XE-5.1) |
| Không khớp hoặc ngoài phạm vi | `claimed − covered` | Đọc ảnh nếu có tín hiệu `SUM_MISMATCH` và không có điều chỉnh nào làm giảm `covered`; còn lại ở Thẩm định | "Phần không khớp các dòng", hoặc tên điều chỉnh; có cả hai thì ghi cả hai |
| Khách tự chịu | `covered − approved` | Thẩm định | Theo `adjustments`: "Khách tự trả" (`COPAY`), "Khấu trừ" (`DEDUCTIBLE`) |
| Giữ lại vì nghi gian lận | `covered` khi đề xuất là `SIU_REFERRAL` | Không tách, dừng ở cổng Chốt tiền | "Giữ lại vì nghi ngờ gian lận" |
| Người duyệt hạ | `approved − decision.proposedAmount` | Chốt tiền | "Thấp hơn đề xuất" |
| Hạn mức cắt | `decision.proposedAmount − decision.approvedAmount` | Chốt tiền | "Vượt hạn mức còn lại" |

- Bất biến: tổng các khoản tách ra cộng số còn lại **bằng đúng** tổng hóa đơn. Có test cho mọi hồ sơ mẫu.
- Điều chỉnh chỉ được nhắc tới khi nó thật sự làm đổi số tiền. Báo cáo của hồ sơ bị loại trừ hay nghi gian lận vẫn có thể kèm dòng đồng chi trả đã tính trước đó; hiện dòng đó là giải thích sai.
- API không trả `covered` hay `claimed` (ảnh mờ, LLM lỗi) thì không tách sợi nào và mốc ghi "chưa tính được". Trang không đoán.
- Người duyệt chốt cao hơn đề xuất (được phép tới `coveredAmount`) thì phần tách ở Thẩm định nhỏ lại tương ứng, và mốc Chốt tiền ghi "cao hơn đề xuất …".
- Khoản khác 0 luôn có ít nhất một sợi, dù nhỏ hơn 1/40 hóa đơn. Dòng dưới dải ghi mỗi sợi ứng với bao nhiêu tiền.
- Câu chi tiết (VD "Đồng chi trả 20%: khách tự trả 240.000") lấy nguyên văn từ `adjustments[].detail`, trang không tách số từ câu chữ.

## 6. Hai màn hình

Một `index.html`, đổi màn hình bằng hash. Link cũ `http://localhost:8080/#CLM-…` vẫn chạy.

### 6.1 Xem và duyệt hồ sơ (`#CLM-…`)

```
InsurBank   Nộp hồ sơ   Hồ sơ đang xem            dữ liệu giả lập   reviewer   Đăng xuất
Hồ sơ CLM-2026-7E42…, khám ngoại trú ngày 12/11/2026 tại Phòng khám Đa khoa Lam Hà
Đề xuất chi 960.000 ₫, chờ bạn quyết định
Hóa đơn có một câu ra lệnh cho AI, nên hồ sơ không được tự duyệt.
[ dải tiền và năm mốc ]
─────────────────────────────────────────────────────────────────────────────────────
Hóa đơn (giấy hồng)      Vì sao là 960.000 ₫                    Quyết định của bạn
 dòng, tổng tiền          Tổng tiền hóa đơn      1.200.000       Số tiền chi [960.000]
 chỗ bất thường           Khách tự trả 20%        −240.000       Ghi chú     [       ]
 được tô ngay tại chỗ     AI đề xuất chi            960.000      [Duyệt chi 960.000 ₫]
                         Mức nghi ngờ gian lận: thang 0–100      [Từ chối hồ sơ      ]
                          mốc 30 và 60, từng tín hiệu +điểm
```

Ba cột thẳng hàng với các mốc phía trên. Trên điện thoại, thứ tự là: câu tiêu đề, dải, năm mốc, quyết định, hóa đơn, lý do.

**Câu tiêu đề theo trạng thái.** Đây là danh sách đầy đủ; mỗi dòng có một test:

| API trả về | Tiêu đề | Người duyệt làm được |
| --- | --- | --- |
| `OCR_PENDING`, AI chưa đọc xong | AI đang đọc ảnh hóa đơn | |
| `OCR_PENDING` nhưng AI đã đọc xong, hoặc `ASSESSING` | AI đang đối chiếu với điều khoản hợp đồng | |
| `AWAITING_REVIEW`, có đề xuất | Đề xuất chi 960.000 ₫, chờ bạn quyết định | Duyệt tới `coveredAmount`, từ chối |
| … AI giữ số tiền (`approvedAmount` null) | Cần bạn xác định số tiền, tối đa 55.200.000 ₫ | Phải nhập số, từ chối |
| … `duplicateOfClaimId` có giá trị | Hóa đơn này đã được duyệt chi ở hồ sơ khác | Chỉ từ chối; có link sang hồ sơ kia |
| … Fraud Score từ 60 | Hồ sơ này không duyệt được | Chỉ từ chối |
| … thiếu số tiền, điểm, điều khoản, hoặc `coveredAmount` là 0 | Chưa đủ căn cứ để chi | Chỉ từ chối; nêu lý do (VD ảnh mờ, cần chụp lại) |
| `APPROVED`, lệnh chi chưa có, `PENDING`, `PROCESSING` | Đã duyệt 960.000 ₫, đang chuyển tiền | |
| `APPROVED`, `SUCCEEDED` | Đã chi 960.000 ₫ vào tài khoản khách | |
| `APPROVED`, `UNKNOWN` | Đang hỏi lại ngân hàng về khoản 960.000 ₫ | Ghi rõ: hệ thống không tự chi lại, để tránh chi hai lần |
| `APPROVED`, `FAILED` | Đã duyệt nhưng chưa chi được 960.000 ₫ | Hiện mã lỗi. Chỗ dành cho nút "Chi lại" sau này |
| `REJECTED`, `AI_REJECTED` | Từ chối vì tài xế có nồng độ cồn, hoặc: Không được chi theo điều khoản hợp đồng | |
| `REJECTED`, `REVIEWER_REJECTED` | Người duyệt đã từ chối hồ sơ này | |
| `REJECTED`, `LIMIT_EXHAUSTED` | Không chi được vì đã hết hạn mức năm | |
| `FAILED` | Không xử lý được hồ sơ này | Hiện mã lỗi, hướng dẫn theo từng mã (mục 15) |

- **Hóa đơn hiện ra ngay khi AI đọc xong.** Policy chỉ đổi trạng thái khi thẩm định xong, nên `OCR_PENDING` gồm cả khoảng một phút thẩm định. Trong lúc chờ, trang hỏi thêm `GET /v1/claims/{id}/ocr` mỗi 10 giây (nay chỉ hỏi sau khi hết `OCR_PENDING`). Nhờ vậy câu tiêu đề đúng với việc đang diễn ra.
- `attempts` là số lần lỗi cộng dồn, không cho biết hiện có đang lỗi không. Trang chỉ ghi chuyện đã xảy ra: "Có 1 lần dịch vụ không trả lời, hệ thống đã tự thử lại".
- Kết quả đọc ảnh đã bị dọn (410) hoặc AI tạm nghỉ (503): cột hóa đơn chỉ còn tổng tiền từ báo cáo và một câu giải thích. Lý do và quyết định vẫn đủ.
- `officer` không có quyền duyệt thì thấy "chờ người duyệt" thay cho "chờ bạn quyết định", và không có nút.
- Hồ sơ tự duyệt ghi "Hệ thống tự duyệt" (`reviewedBy = system:auto`).
- Nút khóa theo đúng các điều kiện của `Assessment.checkReviewApproval` và kiểm trùng. Đây chỉ là giao diện: Policy vẫn kiểm lại mọi thứ.
- Mã người duyệt là UUID (`sub`), còn `/api/me` chỉ trả tên đăng nhập, nên trang không ghép được tên. Thân trang ghi "Người duyệt đã chốt", mã nằm trong phần chi tiết kỹ thuật.

**Mã thành lời.** Mười lăm tín hiệu gian lận, các mã điều chỉnh, lý do và lỗi có tên tiếng Việt. Câu bằng chứng lấy nguyên văn từ API. Gặp mã lạ (AI Service có bản mới hơn) thì hiện mã đó cùng câu bằng chứng, trang không hỏng.

**Chi tiết kỹ thuật** nằm trong một mục đóng sẵn ở cuối trang: mã hợp đồng, model và bản prompt, trạng thái LLM, mã ngân hàng, JSON của OCR. Người phỏng vấn hỏi thì mở ra. Trường `buyer_citizen_id` bị che trong JSON.

### 6.2 Nộp hồ sơ (`#nop`, mặc định khi không có hash)

Ba cột: ảnh hóa đơn trên nền giấy hồng (bấm hoặc kéo thả, xem trước được), thông tin hồ sơ (điền sẵn từ ca demo), nút nộp và hồ sơ gần đây. Không có dải tiền, vì chưa có tiền để vẽ.

- Giữ đủ chức năng cũ: các ca demo, "Nộp đồng thời 2 hồ sơ" với một hoặc hai ảnh, dữ kiện sự cố xe, mở hồ sơ theo mã, giới hạn 5 MB.
- Nhãn ngày đổi theo quyền lợi: ngày khám, ngày nhập viện, ngày tai nạn.
- **Hồ sơ gần đây** vẫn nằm trong `localStorage`, nay hiện thêm trạng thái. Trang gọi `GET /v1/claims/{id}` một lần cho mỗi mã đã nhớ (tối đa 20) khi mở màn hình này.

## 7. Quy tắc giữ nguyên

- Không thấy access token. POST gửi `X-XSRF-TOKEN`. `Idempotency-Key` giữ nguyên cho cùng nội dung tới khi trang đọc xong câu trả lời thành công (mục 15).
- Dữ liệu OCR và AI không tin cậy: chỉ gán bằng `textContent`. Câu lệnh giấu trong hóa đơn được tô vàng dưới dạng chữ.
- CSP giữ nguyên, không script hay style inline, không CDN. Vị trí kim trên thang điểm đặt qua thuộc tính DOM `style.left`, CSP cho phép.
- Hỏi API mỗi 2 giây, dừng ở trạng thái cuối hoặc 404. **Chỉ vẽ lại phần có thay đổi**, để số tiền và ghi chú đang gõ dở không mất và nút không mất focus.
- Vùng `aria-live` chỉ còn câu tiêu đề. Hiện nay cả trang là vùng `aria-live`, trình đọc màn hình đọc lại mỗi 2 giây.

## 8. Màu và chữ

| Tên | Mã | Dùng cho |
| --- | --- | --- |
| Dầu | `#0A3A45` | Nền dải tiền, chữ chính |
| Nước | `#E2ECEC` | Nền làm việc |
| Liên hồng | `#FBDFE4`, mực `#9C2F4C` | Hóa đơn, như liên 2 của hóa đơn giấy |
| Nghệ | `#F2A93B` | Đang chờ người |
| Ngọc | `#0B7257` | Tiền được chi |
| Son | `#B5332A` | Bị chặn, bị trừ |

Màu luôn đi kèm chữ. Các cặp chữ và nền chính đã đo, đều đạt tỷ lệ tương phản từ 4,5.

**Phông chữ** lưu trong repo vì CSP không cho tải từ nơi khác. Cả hai theo giấy phép SIL OFL 1.1, được phép phân phối lại:

| Phông | Vai trò | Tệp woff2 (nguồn: `fonts.gstatic.com`, Google Fonts) |
| --- | --- | --- |
| Montagu Slab, đậm 600 | Tiêu đề, số tiền | tiếng Việt 9.848 byte, latin 33.668 byte |
| Alegreya Sans, thường 400 | Nội dung | tiếng Việt 9.108 byte, latin 23.708 byte |
| Alegreya Sans, đậm 700 | Nhãn, nút | tiếng Việt 9.368 byte, latin 23.976 byte |

Tổng 6 tệp, 109.676 byte, kèm hai tệp giấy phép `OFL.txt` lấy từ kho `google/fonts`. Thêm `*.woff2 binary` vào `.gitattributes`. Phông chưa tải xong thì dùng Georgia và Segoe UI.

## 9. Chia file

`app.js` hiện 649 dòng, lẫn gọi API, luật hiển thị và dựng DOM. Tách thành ES module cùng nguồn, không có bước build:

| File | Việc | Test |
| --- | --- | --- |
| `claim-view.js` | Hàm thuần: JSON của API thành câu tiêu đề, năm mốc, khoản tách, quyền bấm nút, tên tiếng Việt | Node, không cần trình duyệt |
| `ribbon.js` | Vẽ dải tiền lên canvas | Chia sợi: Node. Hình: chụp ảnh |
| `api.js` | `fetch`, CSRF, lỗi RFC 9457, 401 | |
| `app.js` | Dựng DOM, đổi màn hình, hỏi API, biểu mẫu | Trình duyệt |
| `app.css`, `fonts/` | Giao diện | Chụp ảnh |

## 10. Kiểm chứng

1. **Test logic**, chạy bằng `node --test`, không `package.json`, không dependency:
   - mỗi dòng của bảng 6.1 một test, và bất biến tiền ở mục 5 cho mọi hồ sơ mẫu;
   - mọi mã tín hiệu trong `mock-data/claims/golden_cases.json` có tên tiếng Việt; mã lạ không làm hỏng trang;
   - file tĩnh không có `innerHTML`, script hay style inline, URL ngoài.
2. **Hồ sơ mẫu** là phản hồi API thật của các hồ sơ demo ngày 28/12 (E3, H4, H5, M4), ghi lại từ database demo còn giữ, đã bỏ số CCCD. Trạng thái không có sẵn (`UNKNOWN`, `FAILED`, ảnh mờ, trùng hóa đơn) dẫn xuất từ các mẫu đó và ghi rõ trong tên.
3. **CI:** thêm bước Node vào `gateway-ci.yml` (`setup-node`, ghim phiên bản) và `make web-test`. `GatewayBffIT` thêm một test: trang, module và phông trả về đúng kiểu nội dung, có CSP.
4. **Trình duyệt, ở máy:** một script nhỏ phục vụ trang với đúng CSP và hồ sơ mẫu, Playwright có sẵn của AI Service chụp mọi trạng thái ở bảy cỡ màn hình, kiểm chồng chữ, bàn phím và lỗi console. Không đưa trình duyệt vào CI: tải thêm vài trăm MB mỗi lần chạy cho một trang tĩnh là không đáng.
5. **Chạy thật:** đủ hệ thống với Keycloak và AI thật, ca E3 từ lúc nộp tới lúc tiền vào tài khoản, hai người dùng. Chụp lại `docs/images/claim-prompt-injection.gif` từ lượt này, vì ảnh ở đầu README đang là giao diện cũ.

Bước 2 và 5 cần Docker Desktop. Riêng đọc ảnh ở bước 5 mất khoảng 10 phút.

## 11. Tài liệu phải sửa cùng PR

`services/api-gateway/README.md` và `CLAUDE.md` (trang web, test), `docs/demo/README.md` (nhãn nút, chỗ xem JSON), README gốc (ảnh động và chữ mô tả).

## 12. Rủi ro

| Rủi ro | Cách xử lý |
| --- | --- |
| Trang nói sai lý do số tiền | Chỉ trừ các số API trả về, câu giải thích lấy nguyên văn, có test bất biến |
| Nút duyệt khóa sai so với Policy | Khóa theo cùng điều kiện; Policy vẫn là nơi quyết định, lỗi 422 hiện nguyên câu |
| AI Service thêm mã mới | Hiện mã và bằng chứng thay vì hỏng |
| Hoạt cảnh làm chậm AI | Chỉ vẽ chấm sáng khi chờ, đo lại trên trang thật |
| Nhìn đẹp mà khó đọc | Mọi số có chữ; duyệt bằng ảnh chụp ở từng trạng thái |

## 13. Ghi nhận ngoài phạm vi

`GET /v1/claims/{id}/ocr` trả nguyên `buyer_citizen_id` cho mọi người có quyền nộp hoặc duyệt. Hợp đồng OpenAPI chỉ nhắc tên người mua và địa chỉ. Dữ liệu demo là giả lập và trang mới che trường này, nhưng nơi chặn đúng là Policy. Việc riêng, không làm ở đây.

## 14. Điều chỉnh ngày 31/12/2026, sau PR 64 và 65

Hai PR về lỗ hổng vào `main` trước trang này, nên thiết kế đổi ba chỗ:

| Thay đổi trên `main` | Trang làm gì |
| --- | --- |
| Người nộp không quyết định được hồ sơ của mình, cả duyệt lẫn từ chối (ADR-0022, 403 `CLAIM_SELF_REVIEW`) | Người nộp có quyền duyệt cũng thấy "chờ người duyệt", kèm câu "Bạn là người nộp hồ sơ này, nên phải có người khác duyệt hoặc từ chối", và không có nút |
| Để biết điều đó trước khi bấm, trang cần `sub` của người đang xem | `/api/me` trả thêm `subject`. Đây là mã của chính người đang đăng nhập, không phải token |
| AI Service không trả `buyer_citizen_id` ra ngoài nữa, nên mục 13 đã xong | Hồ sơ mẫu bỏ khóa này. Trang vẫn xóa nó nếu gặp AI Service bản cũ |

Thêm một lỗi có sẵn được sửa cùng lúc: mọi 403 từng hiện "không có quyền", kể cả khi máy chủ đã nêu lý do cụ thể. Nay 403 có thân thì hiện nguyên câu của máy chủ.

## 15. Điều chỉnh ngày 31/12/2026, sau khi rà soát độc lập

| Điều tìm thấy | Trang làm gì |
| --- | --- |
| Khóa idempotency bị bỏ sớm: hồ sơ thứ hai của một cặp mất mạng, 429 đến sau một lần mất mạng, hoặc 202 đứt giữa chừng đều làm lần bấm sau dùng khóa mới | Chỉ bỏ khóa khi đã đọc trọn câu trả lời thành công của **mọi** hồ sơ trong lần bấm. Giữ khóa sau khi bị từ chối là vô hại: Policy chỉ ghi khóa khi nhận yêu cầu |
| Payment hoặc AI nhận yêu cầu rồi im lặng thì trang đứng, vì Gateway không đặt hạn chờ | Lượt hỏi có hạn: 4 giây cho lệnh chi và nội dung đọc ảnh, 12 giây cho hồ sơ. Quá hạn thì hiện hồ sơ và ghi "chưa hỏi được". Lệnh nộp và duyệt không có hạn, vì bỏ cuộc giữa chừng thì không biết máy chủ đã ghi chưa |
| Lỗi giữa lúc vẽ để lại số tiền và nút duyệt của hồ sơ trước | Ẩn toàn bộ nội dung hồ sơ khi báo lỗi |
| "Cộng khớp tổng tiền" hiện cả khi AI Service chưa kiểm được | Trang tự cộng các dòng và thuế; không đủ số thì ghi "chưa kiểm được tổng" |
| "Ngân hàng từ chối" cho lệnh chưa từng tới ngân hàng (`BANK_NOT_RECEIVED`); "đã nhận tiền" cho hồ sơ mới được duyệt chi | Câu riêng cho từng trường hợp |
| Hồ sơ hỏng vì dịch vụ lỗi vẫn bảo người nộp chụp lại ảnh | Chỉ `OCR_EXTRACTION_UNPARSEABLE` mới bảo chụp lại. `PRODUCT_RULES_UNKNOWN` nói rõ nộp lại không có ích. Mã lỗi hiện ở cột quyết định |
| Chạy thật M4: ba dòng hàng cộng lại 11.454.545, tổng ghi 12.600.000, trang lại nói "cộng khớp tổng tiền" | Tờ hóa đơn có thêm dòng thuế khi thuế khác 0 |
| Lỗi của hồ sơ trước về muộn, hiện dưới hồ sơ đang mở | Kiểm hồ sơ còn mở không rồi mới ghi thông báo |
