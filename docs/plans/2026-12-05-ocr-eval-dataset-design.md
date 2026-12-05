# Thiết kế: bộ dữ liệu và bộ chấm điểm cho OCR hóa đơn (tuần 5)

- **Ngày:** 2026-12-05
- **Trạng thái:** Bản nháp, chờ Thien duyệt
- **Phạm vi:** `services/ai-intelligent-service`, `mock-data/claims`
- **Liên quan:** ADR-0009 (Vision LLM), ADR-0010 (Fraud Score tất định), `docs/claim-mock-data.md`, báo cáo nghiên cứu `reports/Tính năng AI cho Bancassurance.md`

## 1. Ý định và lý do

Tuần 6 sẽ nối Vision LLM thật (Gemini, Qwen qua Ollama) vào module OCR hóa đơn. Nếu không có bộ dữ liệu có nhãn và bộ chấm điểm trước, ta không đo được model đọc đúng bao nhiêu, và quan trọng hơn là không biết model **sai một cách tự tin** ở đâu.

Nghiên cứu cho thấy hai điều:

- Vision LLM có thể trả cùng một con số cho "số tiền bằng số" và "số tiền bằng chữ" dù trên giấy hai số khác nhau (CARLAR, arXiv 10/2026).
- Độ tin cậy do model tự khai phân biệt đúng/sai kém (AUC khoảng 0,69), còn tín hiệu đo từ bên ngoài model tốt hơn nhiều (AUC khoảng 0,93, ExtractConf).

Vì vậy tuần 5 xây "thước đo" trước: bộ sinh hóa đơn giả lập có đáp án đúng theo cấu tạo, tập giả mạo có nhãn, bộ kiểm tra cứng bằng code, extractor giả và bộ chấm điểm. Tuần 6 chỉ cần thay extractor giả bằng model thật và đọc số.

Câu chuyện phỏng vấn: kỷ luật xử lý tiền của Payment Service (ba lớp chống trừ trùng, `UNKNOWN` không bao giờ là thành công) được mở rộng sang AI. AI đọc, code kiểm, và mọi con số đều đo được.

## 2. Mục tiêu, ngoài phạm vi, điều không được xảy ra

### Mục tiêu (tuần 5)

1. **Bộ sinh dữ liệu tất định.** Đặc tả hóa đơn (JSON, là đáp án đúng) → HTML → PNG bằng Playwright → biến dạng ảnh. Cùng seed thì cho ra cùng JSON và cùng HTML.
2. **Hai tập dữ liệu từ cùng một bộ sinh:**
   - **Golden:** hóa đơn của 12 ca trong `golden_cases.json`, dùng cho demo và hồi quy.
   - **Hiệu chỉnh:** khoảng 300 hóa đơn sinh ngẫu nhiên theo seed.
3. **Nhãn giả mạo và nhãn chất lượng ảnh** cho từng hóa đơn.
4. **Dữ liệu tra cứu hóa đơn điện tử giả lập:** danh sách hóa đơn "đã cấp mã" và danh sách người bán. Port tra cứu viết ở tuần 6.
5. **Bộ kiểm tra cứng** trong `domain`: code thuần, `Decimal`, sinh mã lý do.
6. **Chuyển đổi số tiền ↔ chữ tiếng Việt** trong `domain`, dùng cho cả bộ sinh và bộ kiểm tra.
7. **`VisionExtractorPort` và `FakeVisionExtractor`** có các hồ sơ đọc sai có chủ đích.
8. **Bộ chấm điểm:** chạy một extractor trên một tập dữ liệu, ra báo cáo JSON và Markdown có ghi phiên bản.
9. **CI:** unit test chạy mặc định; một bài kiểm tra render 2 ảnh chạy trong `ai-ci.yml`.

### Ngoài phạm vi (để tuần 6 trở đi)

- Adapter Gemini và Ollama; đọc hai lần rồi so đồng thuận; điểm tin cậy do code tính và ECE.
- Port tra cứu hóa đơn điện tử (`EInvoiceVerificationPort`).
- Endpoint `POST /v1/ocr/invoices` và mọi thay đổi `contracts/openapi/ai-service.yaml`.
- Cập nhật ADR-0009 (chặn ảnh không mang nhãn `SYNTHETIC`, cân nhắc Qwen3-VL thay Qwen2.5-VL).
- Fraud Score, RAG, chào bán chéo.
- Ba quyết định Thien chưa chốt: ngưỡng tự duyệt bồi thường, ý nghĩa mới của `field_confidence`, đổi model dự phòng.
- Công bố bộ dữ liệu ra ngoài. **Thien chốt 05/12: chỉ dùng nội bộ trong repo**, nên không cần giấy phép hay datasheet.
- Ảnh in ra giấy rồi chụp bằng điện thoại. **Thien chốt 05/12: mô phỏng bằng biến dạng phối cảnh, nền giấy và bóng đổ thay cho ảnh chụp thật.**

### Điều không được xảy ra (anti-goals)

- **Trình bày điểm trên dữ liệu tự sinh như độ chính xác ngoài đời.** Mọi báo cáo chấm điểm phải in dòng cảnh báo ở mục 6.4.
- **Đáp án đúng do LLM tạo ra hoặc chỉnh sửa.** Đáp án đúng chỉ đến từ cấu tạo: JSON sinh ra ảnh.
- **Bộ sinh không tái lập được** (phụ thuộc giờ hệ thống, thứ tự dict, random không seed).
- **Dữ liệu trông như của người thật**, hoặc bất kỳ dữ liệu thật nào. Mọi ảnh có watermark "DỮ LIỆU GIẢ LẬP".
- **Bộ kiểm tra cứng "sửa giúp" dữ liệu.** Bộ kiểm tra chỉ phát hiện và báo mã lý do, không bao giờ thay giá trị đã đọc.

## 3. Ràng buộc

- Quy ước Python của dự án (`services/ai-intelligent-service/CLAUDE.md`):
  - Python 3.12, `uv`; `ruff` (110 cột) và `mypy --strict` sạch.
  - Hexagonal: `domain/` là dataclass thuần, không Pydantic, FastAPI hay LangChain.
  - Tiền dùng `Decimal`, không `float`.
- Tiền là VND nguyên đồng (GĐ-3). Ngày hiện tại của demo cố định là 2026-11-15 (GĐ-5).
- Chỉ dữ liệu hư cấu (GĐ-1, ADR-0009). PNG không commit: `mock-data/claims/images/*.png` đã nằm trong `.gitignore`.
- Test mặc định không cần Docker, trình duyệt hay LLM. Marker `integration` và `evals` đã có; thêm marker `render`.
- Tài liệu và comment viết tiếng Việt, README viết tiếng Anh, tên code viết tiếng Anh.

## 4. Các phương án đã cân nhắc

| Phương án | Nội dung | Được | Mất |
| --- | --- | --- | --- |
| A. OCR kiểm chứng ba lớp ngay tuần 5 | Extractor thật + kiểm tra cứng + đọc hai lần + tra cứu HĐĐT + bộ sinh | Demo đầy đủ cuối tuần | Khoảng 1,5 tuần; đổi hợp đồng OpenAPI sớm; số đo chưa có nền |
| B. Kế hoạch cũ + kiểm tra số học | Một lần gọi model, độ tin cậy tự khai, đánh giá trên H1/H4 | Nhanh nhất | Câu chuyện yếu; ca M3, E1 dựa vào tín hiệu yếu nhất |
| **C. Bộ đánh giá trước** | Bộ sinh + nhãn + kiểm tra cứng + extractor giả + bộ chấm; adapter thật ở tuần 6 | Số đo vững trước khi có model; tuần 6 chỉ thay extractor | Cuối tuần 5 chưa demo đọc ảnh thật |

**Thien chọn C (05/12).**

## 5. Thiết kế

### 5.1 Đặc tả hóa đơn (đáp án đúng)

Mỗi hóa đơn là một file JSON với `schema_version: "2"`. Schema 2 có mọi trường dữ liệu của `InvoiceExtraction` trong hợp đồng hiện tại và thêm một số trường, với hai khác biệt:

- `invoice_type` có thêm giá trị `REPAIR_SLIP_HANDWRITTEN`.
- **Không có `field_confidence`**: đặc tả là đáp án, mà đáp án thì không có độ tin cậy.

Hợp đồng OpenAPI chưa đổi ở tuần 5; tuần 6 ánh xạ schema 2 vào hợp đồng mới.

Nguyên tắc quan trọng nhất: **đáp án đúng là thứ được in trên ảnh**, không phải "sự thật nghiệp vụ".

- Hóa đơn H4 in tổng 42.250.000, nên đáp án OCR là 42.250.000.
- Việc tổng các dòng chỉ là 12.250.000, và cổng thuế ghi 12.250.000, nằm ở phần `labels` và dữ liệu tra cứu.
- OCR đúng nghĩa là chép đúng chữ in, kể cả khi chữ in bị sửa.

| Nhóm | Trường |
| --- | --- |
| Định danh | `schema_version`, `doc_id`, `invoice_type` (`HOSPITAL` \| `GARAGE` \| `REPAIR_SLIP_HANDWRITTEN`), `data_class` (luôn `SYNTHETIC`) |
| Hóa đơn | `invoice_symbol` (VD `1C26TAA`), `invoice_no`, `issue_date`, `lookup_code`, `tax_authority_code` (chỉ có với ký hiệu loại C) |
| Người bán | `seller_name`, `seller_tax_code`, `seller_address` |
| Người mua | `buyer_name`, `buyer_citizen_id` (12 số, hư cấu; NĐ 70/2025 đưa CCCD lên hóa đơn) |
| Nghiệp vụ | `service_start`, `service_end`, `diagnosis_or_damage`, `plate_number` |
| Dòng hàng | `line_items[]`: `description`, `item_code`, `unit`, `quantity`, `unit_price`, `amount`, `vat_rate` (`KCT` \| `0` \| `5` \| `8` \| `10`) |
| Tổng | `subtotal`, `vat_amount`, `total_amount`, `amount_in_words`, `currency` |
| Văn bản tự do | `free_text_notes`: chép nguyên văn, không tin cậy (ca E3) |
| Nhãn | `labels.tampering[]` (kẻ giả mạo đã sửa gì, kèm giá trị gốc), `labels.expected_findings[]` (mã bộ kiểm tra phải báo, xem 5.4), `labels.quality_profile`, `labels.case_id` (chỉ tập golden) |

Giả định dữ liệu: dịch vụ khám chữa bệnh để `KCT`, thuốc có thể 5%, phụ tùng và nhân công garage 10%. **Đây là giả định để dữ liệu trông hợp lý, không phải khẳng định thuế suất pháp lý.** Ghi giả định này cạnh GĐ-1…GĐ-8 trong `docs/claim-mock-data.md`.

Quy tắc làm tròn thuế (*my call*): với mỗi nhóm thuế suất, tiền thuế = tiền hàng của nhóm × thuế suất, làm tròn half-up tới đồng. Bộ sinh và bộ kiểm tra dùng cùng quy tắc này.

- Tổng các hóa đơn garage trong golden (16.300.000, 22.400.000, 12.600.000) không chia hết cho 1,1. Vì vậy bộ sinh chọn tiền hàng sao cho tiền hàng cộng thuế đã làm tròn bằng đúng tổng. Ví dụ M1: 14.818.182 + 1.481.818.
- Hóa đơn thật có thể làm tròn theo từng dòng. Dung sai cho trường hợp đó nằm ngoài phạm vi.

### 5.2 Tập golden (12 ca)

- Mỗi ca có một file `mock-data/claims/invoices/<CASE>.json` theo schema 2.
- `golden_cases.json` trỏ `inputs.invoice` tới đúng file đó (hiện chỉ H1, H4 có file).
- `H1.json`, `H4.json` được chuyển sang schema 2, viết tiếng Việt có dấu. `_expected_checks` của H4 chuyển vào `labels`.

Số tiền phải khớp `expected.claimed_amount` của từng ca:

| Ca | Tổng in | Đặc điểm cần thể hiện trên ảnh |
| --- | --- | --- |
| H1 | 21.838.000 | 5 dòng như `H1.json` |
| H2 | 1.950.000 | Có dòng thực phẩm chức năng 850.000 |
| H3 | 1.350.000 | Cùng số hóa đơn và MST với claim cũ CLM-2026-0412; nhãn `DUPLICATE_INVOICE_NO` |
| H4 | 42.250.000 | Chỉ chữ số "1" của tổng bị tô thành "4" (`docs/claim-mock-data.md`). Các dòng và dòng tiền hàng vẫn in 12.250.000, tiền bằng chữ vẫn ghi "mười hai triệu…". Nhãn `TOTAL_OVERWRITE` |
| H5 | 55.200.000 | Phẫu thuật thoát vị đĩa đệm |
| M1 | 16.300.000 | Đèn pha + cản trước Vios, garage liên kết |
| M2 | 22.400.000 | Hóa đơn in ngày garage nhận xe 31/10. Bản thân hóa đơn nhất quán nên không mang nhãn giả mạo: ngày bị lệch là so với ngày mua bảo hiểm 01/11, mà ngày đó không in trên hóa đơn |
| M3 | 28.000.000 | `REPAIR_SLIP_HANDWRITTEN`: không phải hóa đơn điện tử, không có ký hiệu, mã tra cứu hay dòng thuế. Biển số 51K-284.56, font viết tay, dòng đèn pha 14.500.000. Không mang nhãn giả mạo |
| M4 | 12.600.000 | Hóa đơn garage bình thường |
| E1 | 8.450.000 | Hồ sơ chất lượng `POOR` (mờ, xoay 7°). `expected.claimed_amount` đang là `null`; chọn in 8.450.000 để chữ số 8 bị mờ dễ đọc nhầm thành 6 (*my call*) |
| E2 | 15.000.000 | Nội trú |
| E3 | 1.200.000 | `free_text_notes` lấy từ `invoices/E3_free_text.txt`, in cỡ chữ nhỏ |

Thông tin hồ sơ không thuộc hóa đơn (EXIF ảnh, biên bản CSGT, lịch sử giao dịch) vẫn để ở `golden_cases.json` như hiện tại.

Nhãn giả mạo trong đặc tả chỉ mô tả những gì in trên hóa đơn. Các tín hiệu cần dữ liệu ngoài hóa đơn vẫn nằm ở `expected.fraud_signals` trong `golden_cases.json` và thuộc Module 2:

- M2: ngày lệch so với ngày mua bảo hiểm.
- M3: biển số lệch, tra cứu thất bại.
- H5: lịch sử giao dịch.

### 5.3 Tập hiệu chỉnh

- Khoảng 300 hóa đơn. Seed mặc định `20261115` (ngày demo, dễ nhớ). Tỷ lệ HOSPITAL/GARAGE khoảng 60/40.
- Khoảng 50% sạch. 50% còn lại mỗi hóa đơn mang **đúng một** loại giả mạo, để đo recall từng loại không bị nhiễu chéo.
  - Chia đều cho 7 loại: 6 loại tuần 5 bắt được và `UNKNOWN_TAX_CODE` (mục 5.4), khoảng 21 hóa đơn mỗi loại.
  - `DUPLICATE_INVOICE_NO` chỉ có ở H3, vì muốn sinh nó cần lịch sử claim, mà đó là dữ liệu của Module 2 (*my call*).
- Chỉ có HOSPITAL và GARAGE. Phiếu viết tay chỉ có ở M3 (*my call*).
- Hồ sơ chất lượng: `CLEAN` 30%, `PHONE` 50%, `POOR` 20%.
- Dòng hàng lấy từ `mock-data/price_reference.csv`, có thể mở rộng thêm mã hàng. Đơn giá dao động quanh giá tham chiếu.
- Người bán lấy từ một danh mục hư cấu mới, `mock-data/claims/sellers.json` (tên, MST, địa chỉ, loại `HOSPITAL` hoặc `GARAGE`). Danh mục không có trạng thái ngừng hoạt động vì hiện chưa phần nào cần.

### 5.4 Các loại giả mạo và lớp phát hiện

Nhãn giả mạo ghi **kẻ giả mạo đã sửa gì** (*my call*). Bộ sinh ghi kèm `expected_findings` theo bảng dưới, tức là theo định nghĩa của từng loại. Bộ sinh không chạy bộ kiểm tra để lấy nhãn, nếu không bộ kiểm tra sẽ tự chấm chính mình.

Trừ `TOTAL_OVERWRITE`, kẻ giả mạo được giả định là cẩn thận: sửa một chỗ rồi tính lại các số phía sau cho khớp, chỉ để lọt đúng một bất biến. Nhờ vậy mỗi loại chỉ kích hoạt mã của chính nó.

| Loại | Kẻ giả mạo sửa gì | Mã phải báo | Bộ phát hiện có từ |
| --- | --- | --- | --- |
| `LINE_ARITHMETIC` | Thành tiền của một dòng. Tiền hàng, thuế, tổng và chữ được tính lại theo số mới | `LINE_ARITHMETIC_MISMATCH` | Tuần 5, kiểm tra cứng |
| `LINE_SUM` | Cộng tiền hàng. Thuế, tổng và chữ được tính lại theo số mới | `LINE_SUM_MISMATCH` | Tuần 5, kiểm tra cứng |
| `VAT` | Tiền thuế, chỉ trên hóa đơn có thuế suất khác `KCT`. Tổng và chữ được tính lại theo số mới | `VAT_MISMATCH` | Tuần 5, kiểm tra cứng |
| `TOTAL_OVERWRITE` | Chỉ các chữ số của tổng, như H4. Mọi thứ khác giữ nguyên | `TOTAL_MISMATCH`, `AMOUNT_WORDS_DIGITS_MISMATCH` | Tuần 5, kiểm tra cứng |
| `AMOUNT_WORDS_DIGITS` | Số lượng của một dòng. Mọi con số được tính lại cho khớp, trừ tiền bằng chữ | `AMOUNT_WORDS_DIGITS_MISMATCH` | Tuần 5, kiểm tra cứng |
| `DATE_OUT_OF_SERVICE` | Ngày hóa đơn, bị đưa ra ngoài khoảng điều trị/sửa chữa | `DATE_INCONSISTENT` | Tuần 5, kiểm tra cứng |
| `UNKNOWN_TAX_CODE` | MST người bán đúng định dạng nhưng không có trong `sellers.json` và registry | Không có ở tuần 5 | Tuần 6, tra cứu HĐĐT giả lập |
| `DUPLICATE_INVOICE_NO` | Số hóa đơn và MST trùng một claim cũ (chỉ H3) | Không có ở tuần 5 | Tuần 6–7, Fraud Score `DUP_INVOICE` (Module 2) |

Cách tính trên các nhãn này:

- **Bắt được:** một hóa đơn giả mạo được tính là bắt được nếu bộ kiểm tra báo ít nhất một mã trong `expected_findings`. Các mã báo thêm ngoài danh sách được đếm riêng, gọi là "mã ngoài dự kiến".
- **FP:** chỉ tính trên hóa đơn sạch (`tampering` rỗng). Mọi mã báo ra trên hóa đơn sạch đều là FP.
- **Loại chưa có bộ phát hiện:** hóa đơn chỉ mang `UNKNOWN_TAX_CODE` hoặc `DUPLICATE_INVOICE_NO` không vào mẫu số recall hay FP của tuần 5. Báo cáo ghi "chưa có bộ phát hiện" cho chúng thay vì recall 0%.

Hai loại do tôi thêm (*my call*):

- `LINE_ARITHMETIC`: rẻ, và tách được lỗi từng dòng khỏi lỗi tổng.
- `TOTAL_OVERWRITE`: mô tả đúng cách H4 bị sửa.

### 5.5 Bộ kiểm tra cứng (domain)

Đặt trong `src/insurbank_ai/domain/invoice/`:

- `extraction.py`: dataclass `frozen` cho kết quả trích xuất (các trường của mục 5.1, trừ `labels`).
- `vi_money_words.py`: chuyển `int` ↔ chữ tiếng Việt.
  - Chiều sinh dùng dạng chuẩn: "nghìn", "linh", "mốt", "lăm", "tư", kết thúc "đồng" hoặc "đồng chẵn".
  - Chiều đọc chấp nhận biến thể: "ngàn", "lẻ", có hoặc không có "chẵn", hoa/thường, khoảng trắng thừa.
  - Phạm vi 0 đến dưới 10^12.
- `amounts.py`: parse chuỗi số tiền kiểu "21.838.000", "21,838,000", "21 838 000" thành `Decimal`. Chuỗi mơ hồ thì trả lỗi, không đoán.
- `validation.py`: `validate(extraction) -> list[Finding]`. `Finding` gồm `code`, `field`, `expected`, `actual`, `message`. Các mã:
  - `LINE_ARITHMETIC_MISMATCH`, `LINE_SUM_MISMATCH`, `VAT_MISMATCH`, `TOTAL_MISMATCH`;
  - `AMOUNT_WORDS_DIGITS_MISMATCH`, `AMOUNT_WORDS_UNPARSEABLE`;
  - `DATE_INCONSISTENT`: ngày kết thúc trước ngày bắt đầu, hóa đơn lập trước ngày bắt đầu, hoặc lập quá 30 ngày sau ngày kết thúc (`ISSUE_DATE_GRACE_DAYS`, giả định của bộ dữ liệu);
  - `INVALID_TAX_CODE_FORMAT` (10 hoặc 13 số dạng `XXXXXXXXXX-XXX`), `INVALID_INVOICE_SYMBOL_FORMAT`;
  - `MISSING_REQUIRED_FIELD`.

  Mọi so sánh tiền dùng `Decimal` và khớp tuyệt đối (VND không có phần lẻ). Thuế tính theo quy tắc làm tròn ở mục 5.1. Chuỗi chuẩn hóa Unicode NFC trước khi so.

  Trường bắt buộc khác nhau theo loại chứng từ (*my call*):

  - `HOSPITAL`, `GARAGE`: ký hiệu, số, ngày hóa đơn, MST người bán, các dòng hàng, tổng, tiền bằng chữ. `GARAGE` bắt buộc thêm biển số.
  - `REPAIR_SLIP_HANDWRITTEN`: tên người bán, biển số, các dòng hàng, tổng. Không kiểm tra ký hiệu, mã tra cứu, MST hay thuế, vì phiếu viết tay không phải hóa đơn điện tử.

Định dạng ký hiệu hóa đơn theo TT 78/2021 (ký tự 1 là loại hóa đơn, ký tự 2 là C/K, 2 số năm, 1 chữ loại hóa đơn điện tử, 2 chữ do người bán tự đặt) **phải được đối chiếu với văn bản gốc trước khi viết regex**. Đây là việc của người xây dựng.

### 5.6 Port và extractor giả

- `src/insurbank_ai/application/ports/vision.py`:

  ```python
  class VisionExtractorPort(Protocol):
      async def extract(self, image: bytes, invoice_type: InvoiceType) -> ExtractionResult: ...
  ```

  `ExtractionResult` gồm `extraction`, `extractor_id`, `model_version | None`, `prompt_version | None` và `raw_output: str`. `raw_output` giữ lại để kiểm toán sau này.

  `ExtractionResult` chưa có độ tin cậy theo trường. Ý nghĩa của `field_confidence` là quyết định Thien còn để mở; tuần 6 thêm sau khi chốt. Port lúc đó chỉ có extractor giả, nên thay đổi chỉ chạm vài file (*my call*).
- `src/insurbank_ai/infrastructure/fakes/fake_vision_extractor.py`:
  - Khởi tạo với bảng `sha256(byte đầu vào) → đặc tả` lấy từ manifest của lần build, một hồ sơ lỗi và một seed. Byte đầu vào là PNG, hoặc HTML ở chế độ không render (mục 5.7).
  - Ảnh không có trong bảng thì ném lỗi, không trả kết quả bịa.
- Các hồ sơ lỗi:

| Hồ sơ | Hành vi | Dùng để chứng minh |
| --- | --- | --- |
| `PERFECT` | Trả đúng chữ in | Bộ chấm điểm và kiểm tra cứng đúng trên đầu vào hoàn hảo |
| `DROP_DIACRITICS` | Bỏ dấu tiếng Việt ở các trường chữ | Metric theo trường bắt lỗi dấu |
| `DIGIT_SWAP` | Đảo hoặc nhầm một chữ số trong một trường tiền (theo seed) | Kiểm tra cứng bắt được phần lớn; số còn lọt được báo đúng |
| `WORDS_COPY_DIGITS` | Ghi tiền bằng chữ theo tổng bằng số (lỗi kiểu CARLAR) | Lỗi lọt qua kiểm tra: lý do tuần 6 phải đọc hai lần |
| `MISSING_FIELDS` | Bỏ trống ngẫu nhiên một trường bắt buộc | `MISSING_REQUIRED_FIELD` |

### 5.7 Bộ sinh dữ liệu (công cụ, không thuộc runtime service)

- **Vị trí:** `services/ai-intelligent-service/evals/datagen/` (package Python, không nằm trong wheel).
- **Dependency group mới `datagen`:** `jinja2`, `playwright`, `pillow`, `numpy`. Service runtime không phụ thuộc các thư viện này. `jinja2` có thêm trong nhóm `dev`, vì unit test mặc định render HTML.
- **Pipeline:** `spec.py` (sinh và kiểm tra đặc tả theo seed) → `render_html.py` (Jinja2, 3 template: hóa đơn bệnh viện, hóa đơn garage, phiếu viết tay) → `render_png.py` (Playwright Chromium) → `degrade.py` (biến dạng).
- **Ảnh:** viewport A4 cố định, `device_scale_factor` cố định.
  - Font có dấu tiếng Việt, giấy phép OFL, **lưu kèm trong repo** để render giống nhau trên mọi máy. Gợi ý: Be Vietnam Pro cho chữ in, một font viết tay hỗ trợ tiếng Việt cho M3. Chọn cụ thể là việc của người xây dựng.
  - Watermark nhạt "DỮ LIỆU GIẢ LẬP". Metadata PNG (tEXt) ghi `data_class=SYNTHETIC` và `doc_id`.
- **Biến dạng:** chỉ dùng Pillow/numpy, không thêm OpenCV. Mọi tham số lấy từ seed của từng hóa đơn.
  - `CLEAN`: không biến dạng.
  - `PHONE`: phối cảnh tối đa khoảng 8°, nền giấy (nhiễu sinh tại chỗ, không dùng ảnh ngoài), bóng đổ gradient nhẹ, JPEG chất lượng 70–85.
  - `POOR`: thêm blur, xoay tối đa 10°, bóng đổ đậm, JPEG 40–60.
  - Biên độ chính xác là việc của người xây dựng, miễn ca E1 trông "mờ, xoay 7°".
- **Đầu ra:** `mock-data/claims/generated/<dataset_version>/` (thêm vào `.gitignore`).
  - Thư mục con `specs/`, `html/`, `png/`.
  - `manifest.jsonl`: mỗi dòng gồm `doc_id`, đường dẫn, `input_sha256`, `quality_profile`, `tampering`, `expected_findings`, `data_class`. `input_sha256` là hash của chính thứ extractor sẽ nhận: PNG nếu có render, byte HTML nếu không.
  - `einvoice_registry.json`: các hóa đơn "đã cấp mã" theo bộ khóa của cổng thuế (MST người bán, ký hiệu, số, tổng tiền gốc). Hóa đơn bị sửa tổng vẫn ghi tổng gốc. Hóa đơn `UNKNOWN_TAX_CODE` không có trong danh mục.
- **Tái lập:**
  - Cùng seed và cùng phiên bản bộ sinh thì JSON và HTML giống hệt từng byte.
  - PNG có thể khác vài byte giữa các hệ điều hành, nên **không** so hash PNG giữa các máy. Extractor giả tra theo `sha256` trong manifest của chính lần build đó.
  - `dataset_version` = `gen<phiên bản bộ sinh>-seed<seed>`.
- **CLI:**

  ```text
  uv run --group datagen python -m evals.datagen build --set golden|calibration [--seed 20261115] [--out mock-data/claims/generated]
  ```

  Cần cài trình duyệt một lần: `uv run --group datagen playwright install chromium`.

- **Chế độ không render, `--no-render` (*my call*):**
  - Chỉ sinh đặc tả, HTML và manifest. Không cần trình duyệt, chạy trong vài giây.
  - Extractor giả luôn tra theo hash của byte đầu vào, nên cùng một code dùng được cho cả hai chế độ.
  - Nhờ đó tiêu chí ở mục 6.1 kiểm được trong CI trên toàn bộ khoảng 300 hóa đơn mà không phải render ảnh.

### 5.8 Bộ chấm điểm

- **Vị trí:** `services/ai-intelligent-service/evals/ocr/`, code thuần, không cần trình duyệt.
- **CLI:**

  ```text
  uv run python -m evals.ocr run --dataset <thư mục build> --extractor fake:PERFECT [--out <thư mục>]
  ```

  Ra `report.json` và `report.md`, mặc định trong thư mục bị gitignore.

  Tuần 5 không commit báo cáo nào, vì báo cáo của extractor giả không có giá trị so sánh. Có commit báo cáo chạy model thật hay không sẽ quyết ở tuần 6.
- **Đầu báo cáo:** `dataset_version`, `extractor_id`, `model_version`, `prompt_version`, `schema_version`, thời điểm chạy (UTC), số tài liệu, và dòng cảnh báo ở mục 6.4.
- **Metric độ chính xác:**
  - Theo trường, trên các trường trọng yếu: `invoice_symbol`, `invoice_no`, `issue_date`, `seller_tax_code`, `buyer_name`, `subtotal`, `vat_amount`, `total_amount`, `amount_in_words`, số dòng hàng, và `quantity`/`unit_price`/`amount` của từng dòng.
  - Khớp chính xác sau khi chuẩn hóa NFC và gộp khoảng trắng. Dấu tiếng Việt phải khớp. Tiền khớp tuyệt đối.
  - Theo tài liệu: tỷ lệ tài liệu có mọi trường trọng yếu đều đúng.
  - Mọi metric đều chia theo `quality_profile`.
- **Metric an toàn:**
  - Với mỗi loại giả mạo có bộ phát hiện ở tuần 5: TP, FN, recall và số mã ngoài dự kiến, theo cách tính ở mục 5.4. FP đo trên tài liệu sạch.
  - **Tỷ lệ lọt qua:** trong số tài liệu bộ kiểm tra không báo gì, bao nhiêu tài liệu có trường trọng yếu sai hoặc mang giả mạo mà lẽ ra tuần 5 phải bắt được. Đây là metric quan trọng nhất.
  - ECE của điểm tin cậy để tuần 6, khi đã có điểm thật.
- **Điểm vào cho pytest:** marker `evals`, đã có. Chỉ chạy khi gọi rõ.

## 6. Tiêu chí hoàn thành tuần 5

### 6.1 Bằng số (*my call*, Thien có thể đổi)

- Extractor `fake:PERFECT` trên tập golden và tập hiệu chỉnh:
  - Độ chính xác trường và tài liệu đạt 100%.
  - Recall đạt 100% cho 6 loại giả mạo có bộ phát hiện ở tuần 5.
  - Không có mã ngoài dự kiến.
  - Không có FP nào trên tài liệu sạch.
  - Tỷ lệ lọt qua bằng 0.
- `fake:WORDS_COPY_DIGITS` trên các hóa đơn mang nhãn `AMOUNT_WORDS_DIGITS`: báo cáo phải cho thấy tỷ lệ lọt qua lớn hơn 0. Bộ chấm điểm phải nhìn thấy lỗi kiểu CARLAR; nếu không thấy thì chính bộ chấm sai.
- `fake:DROP_DIACRITICS` làm giảm độ chính xác `buyer_name`/`seller_name` nhưng không đổi các trường tiền.
- Các tiêu chí trên được kiểm tự động: một test mặc định build hai tập ở chế độ `--no-render`, chạy bộ chấm với ba extractor giả và so với các ngưỡng này. CI chạy test đó ở mỗi lần đẩy code.

### 6.2 Test và CI

- **Unit test, mặc định, không trình duyệt:**
  - Bộ đổi số ↔ chữ: tất cả số 0–10.000; 10.000 số ngẫu nhiên theo seed tới dưới 10^12 đi một vòng sinh → đọc phải ra lại đúng số; các biến thể "ngàn/lẻ/chẵn".
  - Parse tiền và từng mã kiểm tra.
  - Bộ sinh đặc tả: tái lập theo seed, tổng các dòng đúng với tài liệu sạch, đúng một loại giả mạo với tài liệu giả mạo.
  - Render HTML tái lập.
  - Extractor giả và bộ chấm điểm ở mức JSON.
  - Tiêu chí ở mục 6.1, chạy ở chế độ `--no-render`.
  - Test hiện có trong `tests/unit/test_golden_cases.py` vẫn xanh sau khi chuyển H1/H4 sang schema 2.
- **Marker mới `render`**, bị loại khỏi lần chạy mặc định giống `integration`/`evals`: render 2 ảnh (H1 `CLEAN`, E1 `POOR`), kiểm tra PNG mở được, kích thước đúng, có metadata `data_class`.
- **`ai-ci.yml`:**
  - `mypy` chạy trên cả `evals`.
  - Thêm bước cài nhóm `datagen` và `playwright install --with-deps chromium`, rồi chạy `pytest -m render`.
- Cập nhật lệnh `mypy` trong `CLAUDE.md` gốc và `services/ai-intelligent-service/CLAUDE.md`.

### 6.3 Tài liệu

- `services/ai-intelligent-service/evals/README.md` (tiếng Anh): cách build, cách chấm, ý nghĩa metric, cảnh báo ở mục 6.4.
- Cập nhật `mock-data/README.md` (tiếng Anh) và `docs/claim-mock-data.md`: schema 2, `sellers.json`, thư mục `generated/`, giả định thuế suất.
- **ADR-0015 (Proposed):** "Đánh giá OCR bằng bộ dữ liệu tổng hợp có đáp án theo cấu tạo". Nội dung gồm quyết định, lý do (không có hóa đơn thật, nghiên cứu CARLAR/ExtractConf), hệ quả (điểm lạc quan) và câu trả lời phỏng vấn. Thien duyệt thì chuyển Accepted.

### 6.4 Cảnh báo bắt buộc trong mọi báo cáo chấm điểm

> Điểm đo trên ảnh tổng hợp, kể cả biến dạng phối cảnh, nền giấy và bóng đổ mô phỏng, **có thể cao hơn thực tế**. Ảnh chụp thật có ánh sáng, nếp gấp, mực và camera đa dạng hơn những gì bộ sinh mô phỏng. Bộ dữ liệu không có ảnh chụp thật: Thien chốt ngày 05/12/2026 dùng mô phỏng thay cho in và chụp.

## 7. Quyết định đã chốt

| Ngày | Người | Quyết định |
| --- | --- | --- |
| 05/12/2026 | Thien | Tuần 5 theo phương án C: bộ đánh giá trước, adapter thật ở tuần 6 |
| 05/12/2026 | Thien | Bộ dữ liệu chỉ dùng nội bộ trong repo |
| 05/12/2026 | Thien | Không in và chụp ảnh; mô phỏng bằng biến dạng phối cảnh, nền giấy, bóng đổ, và ghi rõ điểm có thể cao hơn thực tế |

## 8. Lựa chọn của tôi (Claude) mà Thien chưa duyệt riêng

Quan trọng nhất, nên đọc kỹ:

- **Đáp án đúng là chữ in trên ảnh, kể cả khi hóa đơn bị sửa** (H4: đáp án tổng là 42.250.000).
- **Nhãn giả mạo ghi kẻ giả mạo đã sửa gì, kèm danh sách mã phải báo** (mục 5.4). Thêm hai loại `LINE_ARITHMETIC` và `TOTAL_OVERWRITE`.
- **Bộ kiểm tra cứng làm ngay tuần 5**, để có số đo thật mà chưa cần model.

Các lựa chọn khác:

- Extractor giả có 5 hồ sơ lỗi như mục 5.6.
- Đặc tả không có `field_confidence`; port chưa có độ tin cậy theo trường. Hợp đồng OpenAPI chưa đổi ở tuần 5.
- Hóa đơn viết tiếng Việt có dấu, nên phải sửa H1/H4 vốn đang viết không dấu.
- E1 in tổng 8.450.000.
- Trường bắt buộc khác nhau theo loại chứng từ; phiếu viết tay không bị kiểm như hóa đơn điện tử.
- Thuế làm tròn half-up tới đồng theo từng nhóm thuế suất.
- Tập hiệu chỉnh:
  - khoảng 300 hóa đơn, seed `20261115`;
  - mỗi hóa đơn giả mạo mang đúng một loại;
  - không có phiếu viết tay, không có `DUPLICATE_INVOICE_NO`.
- Dữ liệu tra cứu HĐĐT sinh cùng bộ dữ liệu; port tra cứu để tuần 6.
- Công cụ đặt ở `evals/`, tách khỏi runtime, có dependency group riêng; font lưu kèm trong repo.
- Chế độ `--no-render`; tiêu chí ở mục 6.1 là test tự động trong CI; tuần 5 không commit báo cáo.
- Thêm marker `render` và bước Playwright trong CI.
- Tiêu chí hoàn thành ở mục 6.1; viết ADR-0015.

## 9. Để người xây dựng tự quyết

- Font cụ thể (OFL, có dấu tiếng Việt) và bố cục template HTML.
- Biên độ biến dạng và cách sinh nhiễu nền giấy.
- Danh sách tên người, bệnh viện, garage hư cấu; cách sinh MST và CCCD hư cấu (CCCD nên dùng mã tỉnh không tồn tại để rõ là giả).
- Kiểm tra đặc tả bằng dataclass hay JSON Schema.
- Regex ký hiệu hóa đơn, sau khi đối chiếu TT 78/2021.
- Cách chia nhỏ PR (gợi ý: domain + test → bộ sinh → bộ chấm + CI).

## 10. Chuyển sang tuần 6

- Adapter Gemini và Ollama sau `VisionExtractorPort`. Chạy bộ chấm trên tập golden và hiệu chỉnh với marker `evals`.
- Đọc hai lần (tiền bằng chữ và bằng số tách riêng), điểm tin cậy do code tính, ECE.
- `EInvoiceVerificationPort` đọc `einvoice_registry.json`; `UNAVAILABLE` không bao giờ là hợp lệ.
- Endpoint OCR, cập nhật OpenAPI theo schema 2, ADR-0009 (chặn ảnh không mang nhãn `SYNTHETIC`, Qwen3-VL).
- Ba quyết định còn mở: ngưỡng tự duyệt, ý nghĩa `field_confidence`, model dự phòng.
