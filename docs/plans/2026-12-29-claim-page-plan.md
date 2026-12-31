# Kế hoạch triển khai: trang hồ sơ bồi thường mới

> **Cho agent thực thi:** BẮT BUỘC dùng sub-skill `superpowers:subagent-driven-development` hoặc `superpowers:executing-plans` để làm từng task. Các bước dùng checkbox (`- [ ]`).

**Mục tiêu:** mở một hồ sơ là đọc được ngay nó đang ở đâu, tiền bị trừ ở bước nào, vì sao, và ai phải làm gì.

**Kiến trúc:** hàm thuần `claim-view.js` biến JSON của API thành mô hình hiển thị; `ribbon.js` vẽ dải tiền; `api.js` gọi Gateway; `app.js` dựng DOM. Tất cả là ES module cùng nguồn, không có bước build.

**Công nghệ:** HTML/CSS/JavaScript thuần, Canvas 2D, `node --test` (Node 24 trên CI, Node 26 trên máy Thien), Playwright 1.65.3 có sẵn trong nhóm `datagen` của AI Service, JUnit 5. Thêm một action: `actions/setup-node@v7`.

**Trạng thái:** Thien duyệt kế hoạch này ngày 29/12/2026, làm native.

**Thiết kế (duyệt 29/12/2026):** [2026-12-29-claim-page-design.md](2026-12-29-claim-page-design.md).

**Chia PR:** một PR, nhánh `feat/gateway-visual-frontend`. Trang nửa cũ nửa mới không demo được.

## Ràng buộc chung

- Không đổi API, không đổi code của Policy, Payment, AI Service. Trong Gateway chỉ đổi `static/` và test.
- Không `package.json`, không thư viện JavaScript, không CDN. CSP giữ nguyên từng ký tự.
- Dữ liệu từ server chỉ đi qua `textContent`. Không script, style hay thuộc tính `on…` viết trong HTML.
- Tiền tính bằng `BigInt`, đơn vị 1/100 đồng, không dùng `Number`.
- Link `#CLM-…` và khóa `localStorage` `insurbank.recentClaims` giữ nguyên.
- Bản nháp `_frontend-draft/` chỉ để tham khảo hình. Code sản phẩm viết lại theo test.
- Comment, tên test, giao diện: tiếng Việt. README và commit message: tiếng Anh.
- Không in mật khẩu demo. `GEMINI_API_KEY` để rỗng ở mọi lượt chạy. Không đụng project Compose `insurbank`, `insurbank-demo-obs`, `insurbank-demo10b`. Không `down -v`.
- Commit kết thúc bằng dòng `Co-Authored-By` của phiên. Duyệt kế hoạch này là cho phép commit ở máy và tải 6 tệp phông cùng 2 tệp giấy phép ở Task 5. **Push và mở PR phải hỏi Thien riêng.**

## Trọng tâm review

1. **Đang gõ số tiền thì trang cập nhật:** số, ghi chú và vị trí con trỏ phải còn nguyên (Task 8).
2. **Mất mạng đúng lúc bấm nộp hay duyệt:** bấm lại phải dùng cùng `Idempotency-Key`, không tạo hai hồ sơ (Task 4).
3. **Chuyển sang hồ sơ khác khi câu trả lời cũ chưa về:** trang không được hiện số tiền của hồ sơ này dưới tên hồ sơ kia (Task 6).
4. **API trả mã lạ, thiếu báo cáo hoặc thiếu số tiền:** trang vẫn hiện được, ghi "chưa tính được", không ghi `NaN` hay `undefined` (Task 2, 3).
5. **Payment không trả lời khi hồ sơ đã duyệt:** ghi "chưa hỏi được lệnh chi", không được ghi là chưa chi hay chi lỗi (Task 3).

## Điểm khác so với thiết kế

| Điểm | Lý do |
| --- | --- |
| Không hiện tên người duyệt. Thân trang ghi "Người duyệt đã chốt", mã `sub` nằm ở phần chi tiết kỹ thuật | `/api/me` chỉ trả tên đăng nhập và scope, không trả `sub`, nên trang không ghép được. Đã sửa trong bản thiết kế |
| Phần hạn mức cắt có tên riêng, "Vượt hạn mức còn lại", tách khỏi phần người duyệt hạ | API có đủ cả `proposedAmount` lẫn `approvedAmount`; gộp lại thì ca E2 giải thích sai |
| `/api/me` trả thêm `subject`; `claimView` nhận thêm `me` và `now`; `ocrView(status, body)` đổi câu trả lời của API thành trạng thái | PR 64 chặn người nộp tự quyết định, trang phải biết người xem là ai. Mục 14 của thiết kế |
| Sửa một lỗi có sẵn: nộp lại sau lỗi mạng đang dùng khóa mới | `services/api-gateway/CLAUDE.md` ghi phải giữ khóa cũ, nhưng `submitOne()` tạo khóa mỗi lần gọi |

## Cấu trúc file

| File (gốc `services/api-gateway/`) | Trách nhiệm |
| --- | --- |
| `src/main/resources/static/claim-view.js` | Hàm thuần: tiền, năm mốc, câu tiêu đề, quyền bấm nút, tên tiếng Việt |
| `src/main/resources/static/ribbon.js` | Lớp `Ribbon`: vẽ và hoạt cảnh |
| `src/main/resources/static/api.js` | `fetch`, CSRF, lỗi RFC 9457, khóa idempotency |
| `src/main/resources/static/app.js` | DOM, đổi màn hình, hỏi API, biểu mẫu |
| `src/main/resources/static/{index.html,app.css,fonts/}` | Khung trang, giao diện, phông |
| `src/test/web/fixtures/*.json`, `fixtures.mjs` | Phản hồi API thật và các biến thể dẫn xuất |
| `src/test/web/*.test.mjs` | Test Node |
| `src/test/web/preview.mjs` | Phục vụ trang với hồ sơ mẫu, đúng CSP, không cần Docker |
| `src/test/web/check_page.py` | Kiểm bằng Chromium ở máy, chụp ảnh |

---

### Task 1: hồ sơ mẫu từ API thật và khung chạy test

**Cần Docker Desktop đang mở.** Dùng lại project `insurbank-demo-e3` đã dừng từ ngày 28/12.

**File:**
- Tạo: `src/test/web/fixtures/{e3,h4,h5,m4}.json`, `src/test/web/fixtures.mjs`, `src/test/web/fixtures.test.mjs`
- Sửa: `Makefile`, `.github/workflows/gateway-ci.yml`

**Giao diện tạo ra:**

```js
// mỗi file .json: { claim, ocr, payout } đúng như ba API trả về; payout null khi chưa có lệnh chi
export const real      // { e3, h4, h5, m4 }
export const derived   // { tên: { claim, ocr, payout, from: 'e3', why: '...' } }
export const all       // { ...real, ...derived }
```

Biến thể trong `derived`, mỗi cái đổi ít trường nhất có thể và ghi `why`: `e3Reading`, `e3ReadButPending` (OCR xong, hồ sơ còn `OCR_PENDING`), `e3Assessing`, `e3Awaiting`, `e3Retried` (`attempts: 1`), `e3Duplicate`, `e3Paying`, `e3Unknown`, `e3PayoutFailed`, `e3PayoutUnavailable`, `e3LimitCut`, `e3LimitExhausted`, `e3ReviewerLower`, `e3ReviewerHigher`, `e3ReviewerRejected`, `e3AutoApproved`, `e3Blurred` (không có số tiền), `e3Failed` (`OCR_EXTRACTION_UNPARSEABLE`), `e3Purged` (OCR 410), `e3NewCodes` (mã tín hiệu, điều chỉnh, trạng thái chi chưa từng có).

- [ ] **Bước 1:** khởi động lại hạ tầng của `insurbank-demo-e3`, Policy, Payment, AI Service và Gateway như lượt 28/12. Đăng nhập `reviewer` qua Playwright, gọi ba API cho bốn mã hồ sơ `CLM-2026-7E42121EC8C0`, `…F0CE339C6655`, `…5EDBA75D35C8`, `…A148867FFB52`, ghi ra bốn file. Chỉ đọc, không nộp hay duyệt gì.
- [ ] **Bước 2:** viết test, chạy với file còn nguyên `buyer_citizen_id` để thấy đỏ:

```js
test('hồ sơ mẫu không chứa số CCCD, token hay cookie', …)      // không khóa buyer_citizen_id khác null, không /\b\d{12}\b/, không 'eyJ'
test('số tiền và quyết định khớp golden_cases.json', …)         // claimed, approved, decision của E3, H4, H5, M4
test('mỗi biến thể ghi rõ dẫn xuất từ mẫu nào và vì sao', …)
```

  Khác biệt đã biết: H4 đo được 70 điểm, golden ghi 75 (báo cáo tuần 10 giải thích). Test không so điểm.
- [ ] **Bước 3:** đặt `buyer_citizen_id` thành `null` trong file, chạy lại, xanh.
- [ ] **Bước 4:** thêm `make web-test`: `node --test "services/api-gateway/src/test/web/*.test.mjs"`. Trong job `build` của `gateway-ci.yml`, trước bước Maven: `actions/setup-node@v7` (`node-version: 24`, `package-manager-cache: false`), rồi chạy cùng lệnh. Thêm `mock-data/claims/golden_cases.json` vào `paths` của cả `push` và `pull_request`.
- [ ] **Bước 5:** dừng hạ tầng bằng `stop`, giữ volume. Commit `test(gateway): record real claim responses as page fixtures`.

### Task 2: đường đi của tiền

**File:** tạo `static/claim-view.js`, `src/test/web/money.test.mjs`.

**Giao diện tạo ra:**

```js
export const STRANDS = 40
export function cents(value)        // "1200000.00" → 120000000n; null, '' hoặc không phải số → null
export function vnd(value)          // 120000000n → "1.200.000 ₫", khoảng trắng trước ₫ là U+00A0; null → "chưa tính được"
export function moneyPath(claim)    // → null khi thiếu claimed hoặc covered; ngược lại:
//   { printed, cuts: [{ node: 1|2|3, amount, label, clause, detail }], held, left }
export function strands(path)       // → [{ node, count }]
```

Luật tách tiền: mục 5 của thiết kế. Số cuối lấy từ `claim.decision` khi có, không thì từ đề xuất của AI. Lưu ý: khi duyệt tay, `decision.proposedAmount` là số của **người duyệt**, không phải của AI (`SubmissionClaimKeys.approveCommand`). `held` là phần giữ lại vì `SIU_REFERRAL`, không phải một khoản tách.

- [ ] **Bước 1:** viết test, chạy, đỏ vì chưa có module:

| Test | Kỳ vọng |
| --- | --- |
| `e3Awaiting` | một khoản: mốc 2, 240.000, "Khách tự trả", SK-4.3; còn 960.000 |
| `h4` | mốc 1, 30.000.000, "Phần không khớp các dòng"; `held` 12.250.000; còn 0 |
| `h5` | không tách khoản nào ở mốc 2 khi AI giữ số tiền; còn = `covered` |
| `m4` | mốc 2, toàn bộ 12.600.000, XE-5.1; không nhắc khấu trừ |
| `e3ReviewerLower` (900.000) | thêm mốc 3, 60.000, "Thấp hơn đề xuất" |
| `e3ReviewerHigher` (1.100.000) | mốc 2 còn 100.000, không có khoản ở mốc 3 |
| `e3LimitCut` | mốc 3, "Vượt hạn mức còn lại", tách riêng với phần người duyệt hạ |
| `e3LimitExhausted` | mốc 3 lấy hết phần còn lại; còn 0 |
| `e3Blurred` | `null`, không ném lỗi |
| bất biến, mọi hồ sơ trong `all` | tổng `cuts` + `held` + `left` = `printed`; không số nào âm |
| `strands`, mọi hồ sơ trong `all` | khoản khác 0 có ít nhất 1 sợi; tổng ≤ 40; còn tiền thì còn ít nhất 1 sợi |
| `strands` với ba khoản, mỗi khoản dưới 1/40 | 3 sợi rời, 37 sợi ở lại |
| `vnd(12345n)` | `"123,45 ₫"` |

- [ ] **Bước 2:** hiện thực tới khi `make web-test` xanh. Commit `feat(gateway): derive the money path of a claim from API amounts`.

### Task 3: câu tiêu đề, năm mốc và quyền bấm nút

**File:** sửa `static/claim-view.js`; tạo `src/test/web/claim-view.test.mjs`.

**Giao diện tạo ra:**

```js
export function claimView({ claim, ocr, payout, canApprove })   // → mô hình dưới đây
// ocr:    { state: 'waiting' | 'ready' | 'failed' | 'purged' | 'missing' | 'unavailable', job }
// payout: null (chưa có lệnh) | Disbursement | { error }
{
  id, subject, headline, note, tone,                    // tone: 'work' | 'wait' | 'stop' | 'paid'
  steps: [{ name, value, detail, state }],              // đúng 5; state: 'done' | 'now' | 'stop' | 'next'
  ribbon: { seed, reach, cuts, active, gate, strandValue }, // reach 0..4; gate: 'none' | 'wait' | 'closed' | 'open'
  invoice, sums, fraud, bank,                           // dữ liệu cột hóa đơn và cột lý do; null khi chưa có
  review: { mode, suggested, cap, message, duplicateOf }, // mode: 'none' | 'waiting' | 'rejectOnly' | 'approve'
  technical: [[nhãn, giá trị]], live                    // live: còn phải hỏi API
}
export function reviewAmount(text, review)              // → { amount: bigint | null, error: string | null }
export function safeOcr(job)                            // bản sao đã che buyer_citizen_id
```

- [ ] **Bước 1:** viết test cho **từng dòng** của bảng 6.1, so nguyên văn tiêu đề, `review.mode` và `live`. Chạy, đỏ.
  Mười lăm dòng ứng lần lượt với: `e3Reading`; `e3ReadButPending` và `e3Assessing`; `e3Awaiting`; `h5`; `e3Duplicate`; `h4`; `e3Blurred`; `e3Paying`; `e3`; `e3Unknown`; `e3PayoutFailed`; `m4`; `e3ReviewerRejected`; `e3LimitExhausted`; `e3Failed`. Thêm `e3AutoApproved`: ghi chú "Hệ thống tự duyệt".
- [ ] **Bước 2:** thêm các test sau:

| Test | Kỳ vọng |
| --- | --- |
| `e3ReadButPending` | "AI đang đối chiếu với điều khoản hợp đồng", đã có hóa đơn |
| `e3Awaiting`, `canApprove: false` | tiêu đề có "chờ người duyệt", `mode: 'waiting'` |
| `e3Retried` | ghi chú "Có 1 lần dịch vụ không trả lời, hệ thống đã tự thử lại" |
| `e3PayoutUnavailable` | "chưa hỏi được lệnh chi", `live: true` |
| `e3Unknown` | `live: true`, ghi chú có "không tự chi lại" |
| `e3Purged` | cột hóa đơn có tổng tiền và câu giải thích; `sums` và `review` vẫn đủ |
| `reviewAmount`, E3 | "1.100.000" được; "1.200.001" → "Tối đa 1.200.000 ₫"; "0" lỗi; rỗng → dùng số đề xuất |
| `reviewAmount('', h5)` | lỗi: phải nhập số, vì AI không đề xuất |
| 15 mã tín hiệu trong `golden_cases.json` | mỗi mã có tên tiếng Việt khác mã |
| `e3NewCodes` | hiện chính mã đó cùng câu bằng chứng của API |
| mọi hồ sơ trong `all` | JSON của mô hình không chứa `undefined`, `NaN`, `null ₫`, `buyer_citizen_id` có giá trị |

- [ ] **Bước 3:** hiện thực. Điều kiện khóa nút chép theo `Assessment.checkReviewApproval` và kiểm trùng hóa đơn, có comment trỏ về hai chỗ đó. Xanh, commit `feat(gateway): describe every claim state in plain Vietnamese`.

### Task 4: gọi API và khóa idempotency

**File:** tạo `static/api.js`, `src/test/web/api.test.mjs`.

**Giao diện tạo ra:**

```js
export function createApi({ fetch, readCookie, onExpired })   // → { get(path), post(path, { body, headers, key }) }
export async function problemText(response)                   // câu lỗi tiếng Việt cho 403, 413, 429 và RFC 9457
export function requestKeys(newKey)                           // → { keyFor(signature), settle(signature, status) }
```

- [ ] **Bước 1:** viết test, đỏ:
  - POST có `X-XSRF-TOKEN` và `Idempotency-Key`; GET không có cả hai;
  - 401 gọi `onExpired` một lần rồi ném lỗi;
  - `keyFor` cùng nội dung trả cùng khóa khi `fetch` ném lỗi mạng, hoặc sau 409;
  - khóa mới khi nội dung đổi, hoặc khi trang đã đọc trọn câu trả lời thành công (sửa 31/12/2026: trước đó 422 và 429 cũng bỏ khóa, xem thiết kế mục 15);
  - hai hồ sơ của một lần "nộp đồng thời" có hai khóa khác nhau;
  - `problemText` với thân không phải JSON không ném lỗi.
- [ ] **Bước 2:** hiện thực, xanh, commit `feat(gateway): keep the idempotency key when a submit is retried after a network error`.

### Task 5: phông chữ, dải tiền và máy chủ xem trước

**File:** tạo `static/fonts/` (6 `woff2`, 2 giấy phép), `static/ribbon.js`, `src/test/web/preview.mjs`, `src/test/web/static-files.test.mjs`; sửa `.gitattributes`, `Makefile`.

**Giao diện tạo ra:**

```js
export class Ribbon { constructor(canvas); show(ribbon, nodes, { jump }) }  // ribbon từ claimView, nodes: 5 hoành độ px
export function strandOrder(cuts)   // → [{ strand, node }] sợi nào rời ở mốc nào; thuần, test được bằng Node
```

- [ ] **Bước 1:** tải 6 tệp từ `fonts.gstatic.com` vào một thư mục trống, kiểm chữ ký `wOF2`, dung lượng và tên phông trong tệp, rồi chép vào `static/fonts/{alegreya-sans-400,alegreya-sans-700,montagu-slab-600}-{vietnamese,latin}.woff2`. Tải hai `OFL.txt` từ kho `google/fonts`. Thêm `*.woff2 binary` vào `.gitattributes`.
- [ ] **Bước 2:** viết `static-files.test.mjs`, đỏ khi thử với một file cố ý vi phạm:
  - không `innerHTML`, `outerHTML`, `insertAdjacentHTML`, `document.write`, `eval(`, `new Function`;
  - HTML không có `<script>` có nội dung, `<style>`, `style=`, `on…=`; không file nào tham chiếu `http://` hay `https://`;
  - mọi `$('id')` trong `app.js` có trong `index.html`; mọi phông trong CSS có file; mỗi phông có giấy phép.
- [ ] **Bước 3:** test `strandOrder`: đúng số sợi mỗi mốc, không sợi nào rời hai lần, các sợi rời trải đều. Hiện thực `ribbon.js`: chỉ vẽ lại chấm sáng khi chờ, đứng yên khi `active` là `false`, theo `prefers-reduced-motion`, vẽ lại khi đổi kích thước.
- [ ] **Bước 4:** viết `preview.mjs`: phục vụ `static/` và ba API từ `all`, mỗi hồ sơ mẫu một `claimId` riêng. Đọc CSP thẳng từ `SecurityConfig.java` để không lệch. Nhận POST nộp và duyệt để chạy được cả luồng. `make web-preview` mở ở `127.0.0.1:8099`. Commit `feat(gateway): add the money ribbon, self-hosted fonts and a preview server`.

### Task 6: màn hình xem và duyệt hồ sơ

**File:** viết lại `static/index.html`, `static/app.css`, `static/app.js`; tạo `src/test/web/check_page.py`; sửa `Makefile`.

**Dùng:** `claimView`, `reviewAmount`, `safeOcr`, `createApi`, `problemText`, `requestKeys`, `Ribbon`. Bố cục, màu, chữ: mục 6.1 và 8 của thiết kế, hình ở bản nháp.

- [ ] **Bước 1:** viết `check_page.py` (Playwright, chạy với `preview.mjs`), đỏ với trang cũ. Kiểm cho mọi hồ sơ trong `all`:
  - tiêu đề trên trang bằng tiêu đề của `claimView`; không lỗi console, không vi phạm CSP;
  - không tràn ngang, không chữ đè nhau ở 320, 390, 768, 901, 1100, 1360, 1920 px;
  - ở 390 px, cột quyết định nằm trước hóa đơn.
- [ ] **Bước 2:** dựng trang. Mỗi phần chỉ vẽ lại khi dữ liệu của nó đổi. Chỉ tiêu đề có `aria-live`. Hỏi hồ sơ mỗi 2 giây, hỏi OCR mỗi 10 giây tới khi có kết quả, lượt sau chỉ bắt đầu khi lượt trước xong. Bỏ mọi câu trả lời của hồ sơ không còn đang mở.
- [ ] **Bước 3:** `make web-check` xanh. Chụp mọi trạng thái vào `services/api-gateway/target/web-shots/`, tự xem từng ảnh và sửa. Commit `feat(gateway): show where the claim money goes and why`.

### Task 7: màn hình nộp hồ sơ

**File:** sửa `static/{index.html,app.css,app.js}`, `src/test/web/check_page.py`.

- [ ] **Bước 1:** thêm kiểm tra, đỏ: chọn ca E3 điền đúng hợp đồng, quyền lợi, ngày; nhãn ngày đổi theo quyền lợi; đổi ca thì bỏ ảnh đã chọn; MOTOR mới hiện dữ kiện sự cố; ảnh trên 5 MB, thiếu ảnh, hai ảnh cho một hồ sơ đều báo lỗi cạnh nút; kéo thả ảnh dùng được; "Nộp đồng thời 2 hồ sơ" gửi hai POST với hai khóa; danh sách gần đây hiện trạng thái; `localStorage` hỏng không làm trang lỗi.
- [ ] **Bước 2:** dựng màn hình `#nop` theo mục 6.2. `make web-check` và `make web-test` xanh. Commit `feat(gateway): redesign the claim submission screen`.

### Task 8: kiểm hành vi trên trình duyệt và trên Gateway thật

**File:** sửa `src/test/web/check_page.py`, `src/test/java/com/insurbank/gateway/GatewayBffIT.java`.

- [ ] **Bước 1:** thêm vào `check_page.py`:
  - gõ dở số tiền và ghi chú, chờ 3 lượt hỏi API: chữ, tiêu điểm và con trỏ còn nguyên;
  - mở hồ sơ A có câu trả lời chậm, chuyển sang B: không chữ nào của A xuất hiện;
  - duyệt chỉ bằng bàn phím; mọi nút có viền tiêu điểm nhìn thấy;
  - duyệt xong: trang cuộn lên, dải chạy tới mốc cuối rồi dừng;
  - bật giảm chuyển động: hai ảnh cách nhau 1 giây giống hệt nhau;
  - đang chờ AI: dưới 10% một nhân CPU.
- [ ] **Bước 2:** thêm `shouldServePageModulesAndFontsWithCsp` vào `GatewayBffIT`: sau đăng nhập, bốn module, CSS và một tệp `woff2` trả 200, đúng `Content-Type`, có CSP; độ dài `woff2` bằng độ dài file gốc (Maven không làm hỏng tệp nhị phân); chưa đăng nhập thì không lấy được `app.js`.
- [ ] **Bước 3:** `mvn -B -f services/api-gateway/pom.xml verify` (cần Docker) xanh. Commit `test(gateway): cover page behaviour, assets and content security policy`.

### Task 9: tài liệu

**File:** `services/api-gateway/README.md`, `services/api-gateway/CLAUDE.md`, `docs/demo/README.md`, `CLAUDE.md` (bảng lệnh).

- [ ] **Bước 1:** README của Gateway (tiếng Anh): hai màn hình, dải tiền, các module, `make web-test`, `make web-preview`, `make web-check`. `CLAUDE.md` của Gateway: thay mục "Trang web". Runbook demo: sửa theo tên nút và chỗ xem mới. Đọc lại từng câu so với trang đang chạy ở `make web-preview`.
- [ ] **Bước 2:** commit `docs(gateway): describe the new claim page`.

### Task 10: chạy thật và ảnh động mới

**Cần Docker Desktop, Ollama, và khoảng trống RAM như lượt 28/12.** Đọc ảnh mất khoảng 10 phút.

- [ ] **Bước 1:** dựng database **mới** trong project Compose riêng `insurbank-demo-web`, dùng model đã tải. Không dùng lại `insurbank-demo-e3`: hóa đơn E3 đã chi ở đó nên nộp lại sẽ bị chặn trùng.
- [ ] **Bước 2:** `officer` nộp E3 qua trang, thấy hóa đơn hiện ra khi đọc xong; `reviewer` duyệt 960.000, thấy tiền tới mốc cuối. Đối chiếu số tiền trên trang với `claim` và `disbursement` trong database. Nộp thêm M4 để thấy ca từ chối.
- [ ] **Bước 3:** trong lúc AI đọc ảnh, đo CPU của tab trình duyệt.
- [ ] **Bước 4:** ghép lại `docs/images/claim-prompt-injection.gif` từ ảnh chụp của lượt này, sửa chữ mô tả trong README gốc cho khớp. Ảnh nào cũng là màn hình thật.
- [ ] **Bước 5:** dừng mọi tiến trình đã mở, giữ volume. Commit `docs: record the demo animation with the new claim page`.

## Kiểm chứng cuối

- [ ] `make web-test`, `make web-check`, `mvn -B -f services/api-gateway/pom.xml verify` xanh trên commit cuối.
- [ ] `make image-smoke SERVICE=api-gateway` xanh: image có đủ phông và module.
- [ ] `git diff --stat origin/main` chỉ có `services/api-gateway/`, `docs/`, `Makefile`, `.gitattributes`, `gateway-ci.yml`, `README.md`, `CLAUDE.md`.
- [ ] Reviewer độc lập đọc cả nhánh với mục "Trọng tâm review". Sửa lỗi nghiêm trọng và quan trọng, mỗi lỗi có test đỏ trước.
- [ ] Hỏi Thien trước khi push và mở PR.
