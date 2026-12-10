# ADR-0016: OCR hóa đơn dùng Vision LLM thật: Gemini chính, Qwen3-VL dự phòng theo tính sẵn sàng, chạy bất đồng bộ

- **Trạng thái:** Supersedes ADR-0009
- **Ngày:** 2026-12-10
- **Người quyết định:** Thien

## Bối cảnh

ADR-0009 chọn Gemini Flash làm Vision LLM chính, Ollama + Qwen2.5-VL làm dự phòng, gọi qua LangChain, và che PII trước khi gửi. Tuần 5 đã xây xong phần đo (ADR-0015): bộ sinh hóa đơn giả lập có đáp án theo cấu tạo, bộ kiểm tra cứng, extractor giả, bộ chấm điểm. Tuần 6 nối model thật vào phần đó. Một spike ngày 2026-12-10 (dữ liệu `gen1-seed20261115`, GPU T4 trên Colab) cho thấy ADR-0009 không còn khớp thực tế ở bốn điểm.

Số liệu spike (Ollama, Qwen3-VL):

| | `4b-instruct` golden 12 | `8b-instruct` golden 12 | `8b-instruct` hiệu chỉnh 60 |
| --- | --- | --- | --- |
| Lỗi extractor | 1 (JSON bị cắt, model lặp vô hạn) | 1 (HTTP 500, runner thiếu bộ nhớ) | 0 |
| Đúng mọi trường trọng yếu | 7/12 | 6/12 | 39/60 |
| `total_amount` | 11/12 | 11/12 | 60/60 |
| Thời gian đọc lần đầu | trung vị 20 s | trung vị 69 s | trung bình 31 s, p90 36 s |

- Tag `qwen3-vl:4b` và `qwen3-vl:8b` là bản thinking: bỏ qua `think:false`, sinh 8-11 nghìn token mỗi ảnh. Phải dùng tag `-instruct` và chặn model có khả năng `thinking`.
- Không có ca sai tiền nào lọt qua bộ kiểm tra. Lỗi có hệ thống (dán số hóa đơn vào ký hiệu, tự điền `subtotal`, diễn đạt lại tiền bằng chữ) sửa được bằng prompt.
- `4b-instruct` không đủ cho bản chạy thật (mất dấu tiếng Việt, đảo ngày với tháng).
- Đọc lần hai bằng cùng model không thêm tín hiệu (`total_amount` trùng 60/60).
- Khoảng 30 s mỗi hóa đơn trên GPU T4, khoảng 8 phút (4b) trên CPU máy dev (16 GB RAM, không GPU). Gọi đồng bộ không chịu được khi phải dùng model dự phòng.
- Gemini chưa được đo (chưa có API key); Gemini free tier có giới hạn request và có thể đổi điều khoản.

Ảnh hóa đơn không che PII được như văn bản, nên quy tắc "luôn qua `pii/masking`" của ADR-0009 không áp dụng được cho ảnh.

## Quyết định

1. **Gemini là model chính, Qwen3-VL `8b-instruct` chạy qua Ollama là dự phòng.** Ollama ghim theo digest (`OLLAMA_VISION_DIGEST`). Khi khởi động gọi `/api/show`, từ chối khởi động nếu model có khả năng `thinking` hoặc digest khác giá trị ghim.
2. **Gọi API bằng `httpx` trực tiếp, không qua LangChain.** Chuỗi dự phòng cần phân biệt chính xác 429, 5xx, timeout và lý do bị chặn; cần giữ nguyên văn đầu ra để kiểm toán. LangChain che mất cả hai.
3. **Dự phòng theo tính sẵn sàng, không theo chất lượng.** Chỉ chuyển Gemini sang Ollama khi Gemini không trả lời được (429, 5xx, timeout, lỗi kết nối, 401/403, bị chặn safety). Đọc sai do bộ kiểm tra bắt và chuyển duyệt tay, không đổi model. JSON hỏng hoặc bị cắt là `ExtractionUnparseable`, job `FAILED`, không gọi model kia.
4. **Cổng nhãn `SYNTHETIC` thay cho che PII với ảnh.** Ảnh PNG phải mang tEXt chunk `data_class=SYNTHETIC` mới được gửi lên Gemini. Ảnh không nhãn (và mọi JPEG) chỉ đi Ollama và không bao giờ quay sang Gemini, kể cả khi Ollama hỏng. Adapter Gemini tự kiểm tra lại nhãn trên chính byte ảnh sắp gửi (hai lớp có chủ ý). **Giới hạn:** nhãn tEXt ai cũng giả được, cổng này chống gửi nhầm do vô ý, không chống người cố tình. Ở ngân hàng thật, cách đúng là không cấu hình Gemini cho dữ liệu khách hàng. Văn bản vẫn qua `pii/masking`.
5. **OCR bất đồng bộ.** `POST /v1/ocr/invoices` trả 202, `GET /v1/ocr/jobs/{jobId}` trả kết quả. Job lưu ở `ai_db.ocr_job`; worker nhận job bằng `FOR UPDATE SKIP LOCKED` kèm `lease_token` và hạn giữ; kết quả chỉ ghi nếu `lease_token` còn khớp. Gọi model nằm giữa hai transaction ngắn, giống ADR-0007. Chủ sở hữu job là cặp (`azp`, `sub`); job của người khác trả 404 (chống IDOR). Kết quả được dọn sau 7 ngày.
6. **`field_confidence` là tỷ lệ đúng đã đo**, do code tra bảng hiệu chỉnh theo (trường, tình huống kiểm tra), không phải điểm LLM tự khai. Bảng ghi `model`, `model_digest`, `prompt_version`; không khớp thì trả `null`.

## Hệ quả

- Tích cực: dự phòng giải thích được trong một câu; mọi con số (kể cả độ tin cậy) đo được trên dữ liệu có đáp án; không giữ kết nối DB trong lúc chờ model 30 s đến 8 phút; bỏ hai dependency LangChain nếu không còn chỗ dùng.
- Tiêu cực / chi phí: nhãn `SYNTHETIC` chỉ là rào chắn vô ý; Gemini phụ thuộc free tier (giới hạn, điều khoản); cần dựng Alembic và migration đầu tiên của `ai_db`; Java phải lấy kết quả trong 7 ngày; không có tín hiệu độc lập thứ hai về độ đúng ở tuần 6.
- Việc phải làm kèm theo: sửa bất biến 8 trong `CLAUDE.md`; đổi trạng thái ADR-0009 trong bảng README thành `Superseded by ADR-0016` (không sửa nội dung ADR-0009); prompt `ocr_invoice.v1.md`; adapter Gemini/Ollama; `EInvoiceVerificationPort`; bảng độ tin cậy và ECE; cập nhật OpenAPI, `docs/architecture.md`, README. Đọc chéo hai model và ngưỡng tự duyệt để tuần 7.

## Phương án đã cân nhắc

| Phương án | Vì sao không chọn |
| --- | --- |
| B. Đọc chéo hai model (Gemini và Qwen cùng đọc, lệch ở trường tiền thì duyệt tay) | Tín hiệu độc lập thật, nhưng trên CPU tốn thêm khoảng 8 phút mỗi hóa đơn; hợp với tuần 7 hơn |
| C. Dự phòng theo chất lượng (bộ kiểm tra báo lỗi thì cho Qwen đọc lại) | Model dự phòng nhiều khả năng yếu hơn; một kết quả đến từ hai model làm kiểm toán rối; spike cho thấy đọc lại không thêm tín hiệu |
| Giữ LangChain (ADR-0009) | Che mã HTTP, lý do bị chặn và đầu ra nguyên văn, đúng thứ chuỗi dự phòng và kiểm toán cần |
| Endpoint đồng bộ | Model dự phòng mất khoảng 8 phút trên CPU, vượt timeout của client và của Gateway |

## Câu trả lời phỏng vấn (1-2 câu)

> Dự phòng chỉ để hệ thống luôn trả lời; độ đúng do bộ kiểm tra bằng code gác và độ tin cậy là tỷ lệ đúng đã đo, nên đổi model không đổi cách ta tin kết quả.
