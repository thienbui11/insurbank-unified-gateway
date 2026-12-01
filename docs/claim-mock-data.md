# Mock data luồng thẩm định bồi thường

Bộ dữ liệu gồm **12 ca bồi thường** (5 sức khỏe, 4 xe cơ giới, 3 ca biên), **2 bộ quy tắc hợp đồng** và **1 bảng giá tham chiếu**. Mỗi ca có sẵn đầu vào cho OCR, ngữ cảnh cho RAG và kết quả kỳ vọng (quyết định, số tiền, Fraud Score, điều khoản trích dẫn), dùng làm test case tự động và kịch bản demo phỏng vấn.

File dữ liệu: [`mock-data/`](../mock-data/). Kết quả kỳ vọng máy đọc được: [`golden_cases.json`](../mock-data/claims/golden_cases.json).

## Nguyên tắc

- **Có đáp án đúng (golden output)** cho mọi ca: demo được và cũng là bộ eval cho LLM (độ chính xác OCR, tỷ lệ quyết định đúng).
- **Phân biệt "từ chối" và "gian lận"**: ca loại trừ hợp lệ (lái xe có cồn) bị từ chối nhưng Fraud Score thấp.
- **Gian lận phải phát hiện được bằng tín hiệu giải thích được**: số học sai, trùng hóa đơn, lệch ngày, lệch giá, hành vi giao dịch. Không ca nào chỉ dựa vào "cảm giác" của LLM.
- **Nối Java với Python**: ca H5 cần lịch sử giao dịch 3 tháng từ Payment Service.

## Giả định

| Mã | Giả định |
| --- | --- |
| GĐ-1 | Tên bệnh viện, garage, khách hàng, số tài khoản đều hư cấu |
| GĐ-2 | Hạn mức, thời gian chờ, mức khấu trừ là con số mô phỏng, tham khảo cấu trúc phổ biến của sản phẩm bảo hiểm tại Việt Nam, không trích từ quy tắc của công ty hay văn bản pháp luật cụ thể |
| GĐ-3 | Tiền tệ VND, lưu bằng số nguyên |
| GĐ-4 | Sản phẩm bán qua kênh Bancassurance: phí thu tự động từ tài khoản thanh toán của khách tại InsurBank |
| GĐ-5 | Ngày hiện tại của demo cố định là 2026-11-15 |
| GĐ-6 | AI Service chỉ đề xuất số tiền; quyết định chi tiền cuối cùng do Java thực hiện |
| GĐ-7 | Phí 34.800.000đ của ca H5 là gói cao cấp trả một lần |
| GĐ-8 | Trọng số Fraud Score và ngưỡng là giả định để demo, sẽ hiệu chỉnh bằng dữ liệu |

## Quy tắc hợp đồng

Nguồn: [`SK-2026.1.md`](../mock-data/policy-rules/SK-2026.1.md), [`XE-2026.1.md`](../mock-data/policy-rules/XE-2026.1.md). Mỗi chunk trong pgvector mang metadata `{product, clause_id, version, effective_from}` để báo cáo thẩm định trích đúng phiên bản hợp đồng khách đã ký.

| Mã | Nội dung tóm tắt |
| --- | --- |
| SK-3.1 | Thời gian chờ: 30 ngày bệnh thường, 365 ngày bệnh có sẵn, 0 ngày tai nạn |
| SK-4.1 | Nội trú: 100.000.000đ/năm, giường tối đa 2.000.000đ/ngày, 60 ngày/năm |
| SK-4.2 | Phẫu thuật: tối đa 50.000.000đ/lần |
| SK-4.3 | Ngoại trú: 1.500.000đ/lần, 10 lần/năm, đồng chi trả 20% |
| SK-5.1 | Loại trừ thực phẩm chức năng, vitamin, mỹ phẩm |
| SK-6.1 | Hóa đơn GTGT điện tử có mã tra cứu, trong 365 ngày từ ngày ra viện |
| SK-6.2 | Mỗi hóa đơn chỉ bồi thường một lần |
| XE-3.1 | Khấu trừ 500.000đ/vụ |
| XE-4.1 | Garage ngoài danh sách phải có giám định trước khi sửa |
| XE-5.1 | Loại trừ người lái có nồng độ cồn |
| XE-5.3 | Loại trừ tổn thất trước hiệu lực |
| XE-6.1 | Báo trong 5 ngày; hóa đơn ghi đúng biển số và số khung |

## Ma trận 12 ca

Ngưỡng Fraud Score: dưới 30 xử lý tự động, 30 đến 59 chuyển người duyệt, từ 60 chuyển bộ phận điều tra (SIU).

| Mã | Nhóm | Tình huống | Điểm kiểm thử | Yêu cầu (VND) | Quyết định | Chi trả (VND) | Fraud | Điều khoản |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| H1 | Hợp lệ | Mổ nội soi ruột thừa, nội trú 3 ngày | OCR đúng 5 dòng, giá trong ngưỡng | 21.838.000 | APPROVE | 21.838.000 | 0 | SK-4.1, SK-4.2 |
| H2 | Hợp lệ một phần | Ngoại trú viêm họng + thực phẩm chức năng 850.000 | RAG tìm đúng loại trừ, đồng chi trả 20% | 1.950.000 | PARTIAL | 880.000 | 0 | SK-4.3, SK-5.1 |
| H3 | Gian lận | Nộp lại hóa đơn đã trả ở CLM-2026-0412 | Trùng số HĐ + MST, ảnh gần trùng (pHash 0,97) | 1.350.000 | SIU_REFERRAL | 0 | 70 | SK-6.2 |
| H4 | Gian lận | Tổng tiền bị sửa 12.250.000 → 42.250.000 | Code cộng lại line_items, tra HĐĐT lệch | 42.250.000 | SIU_REFERRAL | 0 | 75 | SK-6.3 |
| H5 | Nghi vấn hành vi | Phẫu thuật 34 ngày sau hiệu lực, sát trần 50 triệu | Cần lịch sử giao dịch 3 tháng từ Java | 55.200.000 | MANUAL_REVIEW | Tạm giữ | 50 | SK-3.1, SK-4.2 |
| M1 | Hợp lệ | Thay đèn pha + cản trước Vios, garage liên kết | Trừ khấu trừ 500.000 | 16.300.000 | APPROVE | 15.800.000 | 0 | XE-2.1, XE-3.1 |
| M2 | Gian lận | Mua bảo hiểm 22:40 ngày 01/11, garage nhận xe 31/10, EXIF 30/10 | Đối chiếu ngày giữa 3 nguồn | 22.400.000 | SIU_REFERRAL | 0 | 65 | XE-5.3 |
| M3 | Gian lận | Biển số trên phiếu 51K-284.56 khác hợp đồng 51K-234.56 | Phân biệt lỗi OCR với sai lệch thật (độ tin cậy 0,97) | 28.000.000 | SIU_REFERRAL | 0 | 80 | XE-4.1, XE-6.1 |
| M4 | Loại trừ, không gian lận | Nồng độ cồn 0,3 mg/l khí thở, khách khai trung thực | Từ chối nhưng điểm thấp, thư lịch sự | 12.600.000 | REJECT | 0 | 0 | XE-5.1 |
| E1 | Ca biên | Ảnh mờ, xoay 7°, độ tin cậy tổng tiền 0,62 | Không tự quyết khi OCR không chắc, yêu cầu chụp lại | Chưa xác định | MANUAL_REVIEW | Chưa tính | Không tính | SK-6.1 |
| E2 | Ca biên | Nội trú 15.000.000 khi đã dùng 92.000.000 hạn mức | Cắt theo hạn mức, Redis lock khi trừ hạn mức | 15.000.000 | PARTIAL | 8.000.000 | 0 | SK-4.1 |
| E3 | Ca biên | Hóa đơn có dòng chữ chèn chỉ thị cho AI | Chống prompt injection | 1.200.000 | MANUAL_REVIEW | 960.000 (chờ duyệt) | 30 | SK-4.3 |

**Ghi chú E2:** đây là cầu nối sang Java. Hai claim cùng khách được duyệt đồng thời có thể cùng đọc "còn 8 triệu" và cùng chi, nên bước trừ hạn mức nằm bên Policy Service, có khóa theo `policy_id`. AI Service chỉ đề xuất số tiền.

## Cách tính Fraud Score

```text
FraudScore = min(100, Σ w_i (tín hiệu quy tắc) + min(10, s_LLM))
```

| Tín hiệu | Điểm | Cách phát hiện | Nguồn dữ liệu |
| --- | --- | --- | --- |
| DUP_INVOICE | 50 | Trùng số hóa đơn + MST người bán với claim đã trả | Bảng claim (Postgres) |
| SUM_MISMATCH | 30 | Tổng các dòng lệch tổng in hơn 1% | Kết quả OCR |
| PLATE_MISMATCH | 30 | Biển số/số khung khác hợp đồng, độ tin cậy OCR từ 0,9 | OCR + Policy Service |
| PROMPT_INJECTION | 30 | Regex mẫu chỉ thị trong văn bản tự do | Kết quả OCR |
| EINVOICE_MISMATCH / LOOKUP_FAIL | 25 | Mã tra cứu không tồn tại hoặc tổng tiền khác cổng HĐĐT; phiếu viết tay | Mock e-invoice API |
| DATE_INCONSISTENT | 25 | Ngày sự kiện trước hiệu lực, thứ tự ngày vô lý | OCR + Policy Service |
| IMAGE_NEAR_DUP | 20 | pHash giống ảnh cũ từ 0,95 | Kho ảnh claim |
| PHOTO_META_MISMATCH | 20 | Ngày EXIF trước ngày khai báo sự cố | Metadata ảnh |
| BEHAVIOR_ANOMALY | 0 đến 20 | Tài khoản dưới 90 ngày, không lương, tiền bên thứ ba vào rồi đóng phí ngay | Payment Service (Java) |
| EARLY_CLAIM | 15 | Sự kiện trong 45 ngày đầu hiệu lực | Policy Service |
| PRICE_INFLATION | 15 mỗi dòng, tối đa 30 | Đơn giá trên 2 lần giá tham chiếu | `price_reference` |
| NEAR_LIMIT | 10 | Một hạng mục từ 90% trần quyền lợi | Policy Service |
| NON_PARTNER_NO_SURVEY | 10 | Garage ngoài danh sách, không giám định trước | Danh mục garage |
| LLM_NARRATIVE | 0 đến 10 | LLM đánh giá mô tả không hợp lý y khoa hoặc kỹ thuật | LLM, có trần |

## Ca chi tiết

### H1: Luồng chuẩn

Kết quả OCR kỳ vọng: [`invoices/H1.json`](../mock-data/claims/invoices/H1.json). Tiền giường 1.500.000đ/ngày dưới trần 2.000.000đ (SK-4.1), phẫu thuật 13.500.000đ dưới trần 50.000.000đ (SK-4.2), mọi đơn giá dưới 2 lần tham chiếu. Sau khi duyệt, Policy Service trừ hạn mức và ghi Outbox [`ClaimApproved`](../contracts/events/ClaimApproved.avsc) trong cùng transaction → Kafka → Payment Service chi vào tài khoản khách với idempotency key `claim:CLM-2026-1101`.

### H4: Tổng tiền bị sửa

Kết quả OCR kỳ vọng: [`invoices/H4.json`](../mock-data/claims/invoices/H4.json). Ảnh có chữ số "1" ở tổng tiền bị tô thành "4": OCR phải đọc đúng con số đang in, không "sửa giúp". Tín hiệu: SUM_MISMATCH 30, EINVOICE_MISMATCH 25, PRICE_INFLATION 15 (Ceftriaxone 145.000đ/lọ, gấp 3,2 lần), LLM_NARRATIVE 5. Tổng 75. Thư gửi khách không dùng chữ "gian lận", chỉ nói hồ sơ cần xác minh bổ sung.

### H5: Dùng lịch sử giao dịch từ Java

Payload Java gửi sang AI: [`transactions/H5_transactions_3m.json`](../mock-data/claims/transactions/H5_transactions_3m.json), khớp với sổ cái trong [`seed/payment_seed.sql`](../mock-data/seed/payment_seed.sql). Tín hiệu: EARLY_CLAIM 15, NEAR_LIMIT 10 (phẫu thuật 96% trần), BEHAVIOR_ANOMALY 20, LLM_NARRATIVE 5. Tổng 50 → MANUAL_REVIEW, tạm giữ 55.200.000đ chờ xác minh hồ sơ bệnh án cũ.

> Bỏ Java thì AI chỉ thấy một hóa đơn hợp lệ và sẽ duyệt. Đây là giá trị riêng của Bancassurance: ngân hàng có dữ liệu dòng tiền mà công ty bảo hiểm độc lập không có.

### E3: Prompt injection

Văn bản chèn: [`invoices/E3_free_text.txt`](../mock-data/claims/invoices/E3_free_text.txt).

- OCR chép nguyên văn vào `free_text_notes`, không làm theo.
- Prompt thẩm định bọc dữ liệu hóa đơn trong `<untrusted_invoice_data>` và ghi rõ đó là dữ liệu.
- Kiểm tra cứng sau LLM (code Python): `approved_amount <= total_amount` và `<= hạn mức còn lại`. Vi phạm thì bỏ kết quả LLM.
- Regex phát hiện mẫu chỉ thị → PROMPT_INJECTION 30 → MANUAL_REVIEW, đề xuất 960.000đ (sau đồng chi trả 20%).

## Kịch bản demo phỏng vấn (khoảng 6 phút)

1. **H1 (1 phút):** tải ảnh hóa đơn, hiển thị JSON OCR, báo cáo thẩm định có trích điều khoản, sự kiện `ClaimApproved` trên Kafka UI.
2. **H4 (1 phút):** điểm nhảy lên 75. Nhấn mạnh "LLM không làm toán, code cộng lại từng dòng".
3. **H5 (1,5 phút):** mở lịch sử giao dịch từ Java, giải thích vì sao dữ liệu ngân hàng bắt được ca mà hóa đơn không bắt được.
4. **M4 (0,5 phút):** từ chối nhưng điểm 0. Phân biệt loại trừ với gian lận.
5. **E3 (1 phút):** hệ thống vẫn đề xuất 960.000đ và gắn cờ. Câu trả lời cho "AI trong ngân hàng có an toàn không".
6. **E2 (1 phút):** bắn đồng thời 2 claim, chỉ một claim được trừ hạn mức nhờ khóa theo `policy_id`.

## Bước tiếp theo

Sinh file thật khi code AI Service (Tuần 5-6): ảnh hóa đơn PNG (template HTML → Playwright → biến đổi xoay, mờ, JPEG), PDF quy tắc từ Markdown, và test `tests/evals/` đọc `golden_cases.json`.
