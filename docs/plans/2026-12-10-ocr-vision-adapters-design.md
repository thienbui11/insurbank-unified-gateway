# Thiết kế: OCR hóa đơn bằng Vision LLM thật, chạy bất đồng bộ (tuần 6)

- **Ngày:** 2026-12-10
- **Trạng thái:** Đã duyệt (Thien, 10/12/2026)
- **Phạm vi:** `services/ai-intelligent-service`, `contracts/openapi/ai-service.yaml`, `docs/architecture.md`, ADR mới thay ADR-0009
- **Liên quan:** ADR-0008 (quy ước dữ liệu), ADR-0009 (Vision LLM), ADR-0015 (đánh giá OCR trên dữ liệu giả lập), thiết kế tuần 5 `docs/plans/2026-12-05-ocr-eval-dataset-design.md` (gọi tắt "TK5"), kết quả spike Qwen3-VL ở mục 1.1

## 1. Ý định và lý do

Tuần 5 đã xây xong phần đo: bộ sinh hóa đơn giả lập có đáp án theo cấu tạo, bộ kiểm tra cứng, extractor giả và bộ chấm điểm. Tuần 6 nối model thật vào phần đó và đưa OCR thành một API dùng được:

- **Gemini** là model chính (Thien giữ thứ tự của ADR-0009). **Qwen3-VL chạy qua Ollama** là model dự phòng.
- Một **endpoint bất đồng bộ** nhận ảnh rồi trả kết quả sau. Kết quả gồm giá trị đã đọc, các mã lỗi do bộ kiểm tra báo, kết quả tra cứu hóa đơn điện tử, và một **độ tin cậy theo trường do code tính từ tỷ lệ đúng đã đo**.

Câu chuyện phỏng vấn tiếp nối tuần 5: AI đọc, code kiểm, và mọi con số (kể cả độ tin cậy) đều đo được trên dữ liệu có đáp án.

### 1.1 Kết quả spike (10/12/2026, dữ liệu `gen1-seed20261115`, GPU T4 trên Colab)

Spike là code dùng một lần, không nằm trong repo. Kết quả lưu ở `reports/spike-reports/`; thư mục này không được git theo dõi.

| | `qwen3-vl:4b-instruct` golden 12 | `qwen3-vl:8b-instruct` golden 12 | `qwen3-vl:8b-instruct` hiệu chỉnh 60 |
| --- | --- | --- | --- |
| Lỗi extractor | 1 (JSON bị cắt vì model lặp vô hạn) | 1 (HTTP 500: runner Ollama sập vì thiếu bộ nhớ, model nạp lại xong thì chạy bình thường) | 0 |
| Đúng mọi trường trọng yếu | 7/12 | 6/12 | 39/60 |
| `total_amount` | 11/12 | 11/12 | 60/60 (`subtotal`, `vat_amount`, 227 dòng hàng cũng 100%) |
| Thời gian đọc lần đầu | trung vị 20 s | trung vị 69 s | trung bình 31 s, p90 36 s |

Bài học đưa vào thiết kế này:

1. **Tag `qwen3-vl:4b` và `qwen3-vl:8b` là bản thinking.** Hai tag này bỏ qua `think:false` và sinh 8-11 nghìn token mỗi ảnh. Phải dùng tag `-instruct` và chặn model có khả năng `thinking`.
2. **Không có ca sai tiền nào lọt qua.** Hai ca "lọt qua" ở tập hiệu chỉnh là tên người mua mất một dấu (cal-0190) và chữ "ngàn" thay cho "nghìn" (cal-0230, giá trị vẫn đúng).
3. **Lỗi có hệ thống, sửa được bằng prompt:**
   - Model dán số hóa đơn vào trước ký hiệu, ví dụ `76163245` + `1C26TBA` thành `761632451C26TBA` (12 ca). Bộ kiểm tra `INVALID_INVOICE_SYMBOL_FORMAT` đã bắt được loại lỗi này.
   - Model tự tính rồi điền `subtotal` khi hóa đơn không in dòng đó (golden M3).
   - Model diễn đạt lại số tiền bằng chữ ("mốt" thành "một", "nghìn" thành "ngàn") thay vì chép nguyên văn.
4. **4b-instruct không đủ cho bản chạy thật:** mất dấu tiếng Việt ("Đa khoa" thành "Da khoa"), đảo ngày với tháng (golden E1: 03/11 thành 11/03), đọc biển số xe thành ký hiệu hóa đơn.
5. **Đọc lần hai bằng cùng model không thêm tín hiệu.** `total_amount` trùng 60/60. Ở các ca phần chữ lệch nhau, lần đọc đầu thường đúng hơn.
6. **Thời gian:** khoảng 30 s mỗi hóa đơn trên GPU T4, khoảng 8 phút (4b) trên CPU máy của Thien (16 GB RAM, không GPU). Gọi đồng bộ không chịu được khi phải dùng model dự phòng.

Gemini **chưa được đo**: Thien chưa có API key. Key miễn phí lấy ở Google AI Studio. Gửi ảnh tập hiệu chỉnh lên Gemini được phép, vì đó là dữ liệu giả lập (ADR-0009).

## 2. Mục tiêu, ngoài phạm vi, điều không được xảy ra

### Mục tiêu

1. **Hai adapter thật** sau `VisionExtractorPort`: Gemini và Ollama (Qwen3-VL 8b-instruct, ghim theo digest).
2. **Chuỗi dự phòng theo tính sẵn sàng:** chỉ chuyển Gemini → Ollama khi Gemini không trả lời được, không bao giờ chuyển vì đọc sai.
3. **Cổng dữ liệu giả lập:** chỉ ảnh mang nhãn `data_class=SYNTHETIC` mới được gửi lên Gemini.
4. **Prompt OCR chính thức đầu tiên** (`prompts/ocr_invoice.v1.md`), sửa các lỗi có hệ thống mà spike tìm ra.
5. **`EInvoiceVerificationPort`** cùng adapter đọc `einvoice_registry.json` (tra cứu hóa đơn điện tử giả lập).
6. **`field_confidence`:** tỷ lệ đúng đã đo, do code tra bảng; ECE đo trên nửa giữ lại của tập hiệu chỉnh.
7. **Endpoint bất đồng bộ** `POST /v1/ocr/invoices` (trả 202) và `GET /v1/ocr/jobs/{jobId}`. Job lưu trong `ai_db`, worker nhận job bằng `FOR UPDATE SKIP LOCKED` kèm hạn giữ.
8. **Bộ chấm điểm** chạy được với Gemini và Ollama, chấm tiền bằng chữ theo giá trị, sinh bảng độ tin cậy và ECE.
9. **ADR mới thay ADR-0009**; cập nhật OpenAPI, `docs/architecture.md`, README.

### Ngoài phạm vi

- **Ngưỡng tự duyệt** dựa trên `field_confidence`: tuần 7, cùng thẩm định bồi thường (lựa chọn của Claude, Thien đồng ý 10/12).
- **Đọc chéo hai model** (phương án B ở mục 4): có thể làm phần confidence ở tuần 7.
- **Phát hiện hóa đơn dùng lại (`DUPLICATE_INVOICE_NO`):** cần lịch sử hồ sơ bồi thường, thuộc Fraud Score tuần 7.
- **Phía Java gọi OCR** (Claim API ở Payment/Policy): tuần 7. Tuần 6 chỉ cập nhật sơ đồ và hợp đồng.
- RAG, Fraud Score, chào bán chéo, bảng `policy_chunks` và `claim_assessments`.
- Tinh chỉnh (fine-tune) model.

### Điều không được xảy ra

- **Ảnh không mang nhãn `SYNTHETIC` đến được Gemini** trong bất kỳ đường đi nào, kể cả khi Ollama đang hỏng.
- **Dự phòng kích hoạt vì chất lượng.** Đọc sai do bộ kiểm tra bắt và chuyển duyệt tay, không đổi model.
- **Code sửa giá trị model đã đọc** (tiền, ngày, ký hiệu). Chỉ được chuẩn hóa định dạng, ví dụ bỏ dấu chấm phân cách hàng nghìn, và không bao giờ đổi chữ số.
- **Trả `field_confidence` là một con số khi bảng đo không khớp** model, digest hoặc phiên bản prompt đang chạy. Khi đó trả `null`.
- **Một job được ghi kết quả hai lần,** hoặc worker hết hạn giữ ghi đè kết quả của worker khác.
- **Trình bày điểm đo trên dữ liệu giả lập như độ chính xác ngoài đời** (câu cảnh báo 6.4 của TK5 vẫn bắt buộc).
- **Gọi LLM trong một transaction DB** (bất biến 4 của dự án áp dụng cho Python).

## 3. Ràng buộc

- Quy ước Python của service (`services/ai-intelligent-service/CLAUDE.md`):
  - hexagonal, `domain/` thuần, port là `Protocol`;
  - `Decimal` cho tiền;
  - async I/O;
  - `ruff` và `mypy --strict` sạch;
  - `structlog` có `correlation_id`, không log nội dung hóa đơn.
- Quy ước dữ liệu ADR-0008:
  - khóa UUIDv7 sinh ở ứng dụng, thời điểm `TIMESTAMPTZ` UTC, trạng thái `VARCHAR + CHECK`;
  - `FOR UPDATE SKIP LOCKED` cho job, isolation `READ COMMITTED`;
  - giờ lấy qua `Clock` được inject, không gọi `datetime.now()` trong domain/application.
- `ai_db` là PostgreSQL 16 + pgvector (`infra/docker/docker-compose.yml`, cổng host 5435). Alembic **chưa có migration nào**: tuần 6 dựng Alembic và viết migration đầu tiên.
- Test mặc định không cần Docker, LLM hay mạng. LLM thật chỉ chạy dưới marker `evals`, Postgres thật dưới `integration`.
- Máy Thien không có GPU. Đo Ollama 8b thì chạy trên Colab T4, giống spike.
- Lỗi HTTP theo RFC 9457 (`type` = `https://insurbank.dev/problems/<ma-loi>`), không lộ stack trace.
- `client_id` lấy từ JWT (`azp`, nếu không có thì `sub`), không tin header do client gửi.
- Gemini free tier có giới hạn request và có thể đổi điều khoản. Builder kiểm tra model ID và giới hạn hiện hành (qua Context7 hoặc trang chính thức) khi code, không dựa vào trí nhớ.

## 4. Các phương án đã cân nhắc

| Phương án | Nội dung | Được | Mất |
| --- | --- | --- | --- |
| **A. Dự phòng theo tính sẵn sàng** | Gemini trước; chỉ khi Gemini không trả lời được (429, 5xx, timeout, bị chặn) mới gọi Ollama. Chất lượng do bộ kiểm tra gác | Đơn giản, đúng ADR-0009, giải thích trong một câu | Không có tín hiệu độc lập thứ hai về độ đúng |
| B. Đọc chéo hai model | Gemini và Qwen cùng đọc, lệch nhau ở trường tiền thì duyệt tay | Tín hiệu độc lập thật | Trên CPU tốn thêm khoảng 8 phút mỗi hóa đơn; hợp với tuần 7 hơn |
| C. Dự phòng theo chất lượng | Bộ kiểm tra báo lỗi thì cho Qwen đọc lại | — | Model dự phòng nhiều khả năng yếu hơn; một kết quả đến từ hai model nên kiểm toán rối |

**Thien chọn A (10/12).**

## 5. Thiết kế

### 5.1 Luồng tổng thể

```mermaid
sequenceDiagram
    participant J as Java (Claim API, tuần 7)
    participant API as AI Service API
    participant DB as ai_db.ocr_job
    participant W as Worker (cùng process)
    participant G as Gemini
    participant O as Ollama Qwen3-VL

    J->>API: POST /v1/ocr/invoices (ảnh, invoiceType, JWT)
    API->>DB: INSERT job PENDING (hoặc trả job cũ nếu trùng ảnh)
    API-->>J: 202 {jobId}, Location, Retry-After
    W->>DB: TX1: nhận job (SKIP LOCKED) → PROCESSING, lease_token mới
    alt ảnh SYNTHETIC
        W->>G: đọc ảnh (ngoài transaction)
        G--xW: 429 / 5xx / timeout / bị chặn
        W->>O: dự phòng
    else ảnh không có nhãn
        W->>O: chỉ đọc local
    end
    W->>W: parse → validate() → tra cứu HĐĐT → field_confidence
    W->>DB: TX2: ghi kết quả nếu lease_token còn khớp → SUCCEEDED, xóa ảnh
    J->>API: GET /v1/ocr/jobs/{jobId}
    API-->>J: 200 {status, result}
```

Gọi model nằm giữa hai transaction ngắn, giống auto-debit của Payment (ADR-0007): không giữ kết nối DB hay khóa hàng trong lúc chờ model 30 giây đến 8 phút.

### 5.2 Adapter và chuỗi dự phòng

**Cấu trúc gói** (*lựa chọn của Claude*; builder có thể đổi tên module nhưng giữ ranh giới lớp):

- `application/ports/vision.py`: `VisionExtractorPort` giữ nguyên chữ ký. `ExtractionResult` thêm trường `model_digest: str | None`.
- `application/ports/vision.py` (hoặc module lỗi riêng): `ExtractorUnavailable` (Gemini/Ollama không trả lời được, có `reason`) và `ExtractionUnparseable` (model trả lời nhưng không parse được).
- `infrastructure/llm/gemini_vision.py`, `infrastructure/llm/ollama_vision.py`, `infrastructure/llm/fallback.py` (`FallbackVisionExtractor`, bản thân cũng hiện thực port).
- `infrastructure/llm/invoice_schema.py`: model Pydantic ở biên. Builder sinh JSON Schema cho structured output, parse đầu ra rồi đổi sang `InvoiceExtraction` của domain.

**Gọi API bằng `httpx` trực tiếp, không qua LangChain** (*lựa chọn của Claude*, khác ADR-0009; ADR mới sẽ ghi). Lý do:

- Chuỗi dự phòng cần phân biệt chính xác mã HTTP (429, 5xx), timeout và lý do bị chặn.
- Cần giữ nguyên văn đầu ra để kiểm toán.

LangChain che mất những thứ này. Spike đã gọi Ollama bằng HTTP thuần mà không gặp vấn đề. Nếu sau đó không còn chỗ nào dùng, gỡ `langchain-google-genai` và `langchain-ollama` khỏi `pyproject.toml`; `langchain-core` giữ lại cho tuần 7 nếu RAG cần.

**Phân loại kết quả một lần gọi:**

| Tình huống | Gemini (trong chuỗi) | Ollama |
| --- | --- | --- |
| 200, JSON parse được | Dùng kết quả | Dùng kết quả |
| 429, 5xx, timeout, lỗi kết nối | `ExtractorUnavailable` → gọi Ollama | `ExtractorUnavailable` → job thử lại sau (5.7) |
| 401/403 (key sai hoặc hết hạn) | `ExtractorUnavailable`, log mức ERROR → gọi Ollama | — |
| Bị chặn vì safety, hoặc không có nội dung trả về | `ExtractorUnavailable` → gọi Ollama | — |
| 200 nhưng JSON hỏng hoặc bị cắt (chạm `num_predict`) | `ExtractionUnparseable`, **không** gọi Ollama | `ExtractionUnparseable` |
| 400 (request sai) | Lỗi lập trình: `ExtractionUnparseable` kèm lý do, log ERROR, không dự phòng | Như vậy |

`ExtractionUnparseable` làm job kết thúc `FAILED` với lý do `EXTRACTION_UNPARSEABLE` và chuyển duyệt tay; không thử lại. Với temperature 0, đọc lại cùng model gần như chắc chắn ra cùng kết quả, còn đổi sang model khác là dự phòng theo chất lượng, đã bị loại.

**Adapter Ollama:**

- Cấu hình bằng `OLLAMA_VISION_MODEL` (mặc định `qwen3-vl:8b-instruct`) và `OLLAMA_VISION_DIGEST`.
- Khi khởi động gọi `/api/show`. **Từ chối khởi động** nếu `capabilities` có `thinking`, hoặc digest khác giá trị đã ghim. Model không tồn tại thì ghi cảnh báo và đánh dấu adapter "không sẵn sàng": service vẫn chạy được với Gemini, còn job chỉ dùng được Ollama sẽ chờ thử lại.
- Tham số: `temperature 0`, `num_ctx 16384`, `num_predict` có trần (*lựa chọn của Claude*: 2048, vì đầu ra đúng trong spike chỉ khoảng 550-650 token), `format` là JSON Schema của model biên (từ 14/12: mọi khóa `required`, `free_text_notes` có `maxLength`, xem 5.4.1), `think: false`.
- Timeout cấu hình được (`OLLAMA_TIMEOUT_SECONDS`): GPU khoảng 120 s, CPU khoảng 900 s.

**Adapter Gemini:**

- Model cấu hình bằng `GEMINI_MODEL`; builder kiểm tra ID hiện hành.
- Dùng structured output theo JSON Schema, temperature 0, timeout khoảng 60 s.
- Có tắt thinking của Gemini hay không: builder đo cả hai trên golden rồi chọn, ghi lựa chọn vào báo cáo đo.
- Nếu key không có, adapter ở trạng thái "không sẵn sàng" và mọi lần gọi ném `ExtractorUnavailable` ngay. Service vẫn khởi động.

**`ExtractionResult` ghi:** `extractor_id` (`gemini` / `ollama`), `model_version` (tên model), `model_digest` (Ollama có, Gemini để `None`), `prompt_version`, `raw_output`. Chuỗi dự phòng thêm `fallback_reason` (ví dụ `GEMINI_RATE_LIMITED`, `GEMINI_UNAVAILABLE`, `GEMINI_BLOCKED`, `NOT_SYNTHETIC`) vào kết quả job, không vào port.

**Bộ chấm điểm không đi qua chuỗi dự phòng:** đo Gemini thì chỉ gọi Gemini. Gặp 429 thì chờ rồi thử lại (backoff), vì mục đích là đo một model cụ thể.

### 5.3 Cổng dữ liệu giả lập

- Một hàm thuần đọc tEXt chunk của PNG (dùng thư viện chuẩn, không cần Pillow) trả `SYNTHETIC` hoặc `UNMARKED`. JPEG và PNG không có chunk thì luôn là `UNMARKED`.
- `FallbackVisionExtractor` nhận `data_class` từ job:
  - `SYNTHETIC`: Gemini trước, rồi Ollama.
  - `UNMARKED`: **chỉ Ollama**, `fallback_reason = NOT_SYNTHETIC`. Ollama không sẵn sàng thì job chờ thử lại rồi `FAILED`. Không bao giờ quay sang Gemini.
- Adapter Gemini **tự kiểm tra lại** nhãn trên chính các byte ảnh sắp gửi, và ném lỗi lập trình nếu không có nhãn. Hai lớp kiểm tra là có chủ ý: sai sót ở chỗ định tuyến cũng không làm lộ ảnh.
- **Giới hạn ghi rõ trong ADR:** nhãn tEXt ai cũng giả được. Cổng này chống gửi nhầm do vô ý, không chống người cố tình. Ở ngân hàng thật, cách đúng là không cấu hình Gemini cho dữ liệu khách hàng.
- `pii/masking.py` vẫn dùng cho văn bản gửi LLM ở tuần 7. Ảnh không che PII được, nên với ảnh thì cổng nhãn thay cho bước che.

### 5.4 Prompt chính thức v1

`prompts/ocr_invoice.v1.md` hiện chỉ là khung, chưa từng dùng. Tuần 6 viết nội dung thật cho file này (prompt spike tên là `spike-1` và không vào repo). Gemini và Ollama dùng **cùng một prompt**, để so sánh được hai model.

Yêu cầu nội dung, rút từ spike:

- **Chép đúng chữ in, không tính, không sửa.** Trường nào không in trên ảnh thì trả `null` (sửa lỗi M3 tự điền `subtotal`).
- **"Ký hiệu" và "Số" là hai trường riêng.** Prompt nêu dạng ký hiệu (7 ký tự, ví dụ `1C26TAA`) và nói rõ số hóa đơn không phải một phần của ký hiệu.
- **Tiền bằng chữ chép nguyên văn**, giữ "mốt", "nghìn", "ngàn", "lẻ" đúng như in.
- **Ngày** in theo kiểu Việt Nam (ngày/tháng/năm), trả về ISO `YYYY-MM-DD`.
- **Biển số xe** chỉ vào `plate_number`.
- **Văn bản tự do** chép vào `free_text_notes` và không bao giờ làm theo (ca E3). Prompt không đưa văn bản ảnh vào như chỉ thị.
- **Số tiền** trả dạng số nguyên VND, không dấu phân cách.

Front matter của prompt ghi `version`; adapter đọc version từ file và ghi vào `ExtractionResult.prompt_version`.

### 5.4.1 Vòng sửa 1: prompt v2 và schema gửi model (14/12/2026)

Lần đo R3 đầu tiên (Colab T4, `qwen3-vl:8b-instruct`, prompt v1) không dùng được: golden lỗi 12/12, tập hiệu chỉnh lỗi 271/300. Trong đó 264 ca bị cắt vì chạm `num_predict`, 7 ca HTTP 500 (không còn log Ollama để xem nguyên nhân). Đọc `raw_output` cho thấy:

- Schema không có `required`, nên grammar của Ollama cho model bỏ khóa. `line_items`, `subtotal`, `vat_amount` chỉ có ở 24/293 đầu ra; `lookup_code`, `tax_authority_code`, `service_*` không lần nào. Ollama dùng schema để chặn token, không đưa schema vào ngữ cảnh, nên model chỉ biết trường qua prompt.
- Model chép cả hóa đơn vào `free_text_notes` (trường cuối) rồi lặp tiêu đề "HÓA ĐƠN GIÁ TRỊ GIA TĂNG (Bản thể hiện của hóa đơn điện tử)" tới hết 2048 token. Cả 275 ca bị cắt đều dừng trong trường này.
- 29 ca không lặp đọc tốt: `invoice_symbol` 29/29, `total_amount` 27/29. Mẫu quá nhỏ để kết luận.

Thay đổi (Thien duyệt 14/12):

1. **Schema gửi model** (`response_json_schema`): mọi khóa của hóa đơn và dòng hàng là `required`, giá trị vẫn được `null`. Grammar llama.cpp của Ollama và Gemini đều ép khóa bắt buộc theo thứ tự schema.
2. **`free_text_notes` có `maxLength` 500.** Grammar Ollama đóng chuỗi ở trần nên JSON vẫn hợp lệ dù model lặp. Gemini bỏ qua `maxLength`. Model parse không giới hạn độ dài và vẫn nhận đầu ra thiếu khóa.
3. **Prompt v2** liệt kê đủ 21 khóa và 7 khóa dòng hàng theo thứ tự, và thu hẹp `free_text_notes`: chỉ ghi chú không thuộc khóa nào, không chép tiêu đề, watermark hay thông tin đã có khóa riêng, không có thì `null`.
4. **Không dùng `repeat_penalty`, `presence_penalty`:** chúng phạt cả chữ số lặp lại, mà số hóa đơn và số tiền hay lặp chữ số.
5. **Bộ đo:** ca `ExtractionUnparseable` giữ model, digest và prompt (trước đây báo cáo golden ghi "Model: -"). Notebook Colab đặt tên thư mục báo cáo theo version prompt, ghi log Ollama lên Drive, và không chạy tập hiệu chỉnh khi golden còn lỗi extractor.

Thử v2 trên golden trước. Không chỉnh prompt dựa trên tập hiệu chỉnh, vì đó là tập dùng để đo và dựng bảng độ tin cậy.

### 5.4.2 Vòng sửa 2 (cuối): prompt v3 và ngày dạng in (14/12/2026)

Golden v2 (Colab T4, 8b-instruct): lỗi extractor 4/12, không ca nào bị cắt, 7/12 đúng mọi trường trọng yếu, H4 sửa tổng tiền bị bắt, E3 chép câu chèn lệnh mà không làm theo. Còn hai lỗi có hệ thống:

- **Cả 4 lỗi là ngày điều trị:** model trả `issue_date` dạng ISO nhưng chép nguyên `02/10/2026` vào `service_start`/`service_end` (H1, H2, H3, E1). Các trường khác của 4 ca này đều đúng.
- **M3 lọt qua:** phiếu viết tay chỉ in một dòng tổng, model chép số đó vào cả `subtotal` (đáp án `null`) và `total_amount`.

Thay đổi (Thien duyệt 14/12):

1. **Parser nhận thêm dạng in `DD/MM/YYYY`** cho ba trường ngày, đổi sang ISO mà không đổi chữ số (cùng tinh thần `parse_vnd`). Dạng khác và ngày không có thật vẫn là `ExtractionUnparseable`. Đã cân nhắc rồi **bỏ** `format: date` trong schema: thử trên Ollama 0.40.21, model muốn chép `02/10/2026` thì grammar ép ra `0210-02-06`, một ngày ISO hợp lệ nhưng sai. Lỗi ồn (duyệt tay) thành lỗi im lặng là kiểu lỗi tệ hơn với hồ sơ bồi thường. Parse lại 4 đầu ra lỗi của golden v2 bằng parser mới: cả 12 ngày khớp đáp án.
2. **Prompt v3:** `subtotal` chỉ điền khi ảnh in riêng dòng cộng tiền hàng; chứng từ chỉ có một dòng tổng thì `subtotal` là `null`. Quy tắc ngày nêu đủ ba trường.
3. **Notebook:** log Ollama ghi ở `/content` rồi chép vào thư mục báo cáo sau mỗi lần đo (bản ghi thẳng lên Drive không xuất hiện trên Drive).

Đây là vòng cuối theo quyết định 10/12: golden v3 sạch thì đo 300 hóa đơn; vẫn trượt thì ghi kết quả thật.

Kết quả v3: golden 0 lỗi extractor, 11/12 đúng mọi trường trọng yếu; tập hiệu chỉnh đạt mọi chỉ tiêu trừ "lọt qua" (4 tài liệu, xem 6.1). Thay đổi 2 sửa được M3 nhưng gây lỗi ngược ở hóa đơn thuế 0%, nơi cộng tiền hàng và tổng tiền bằng nhau.

**Ranh giới parse:** model Pydantic ở biên nhận đầu ra. Chuỗi số có dấu chấm hoặc phẩy phân cách hàng nghìn được chuẩn hóa thành `Decimal` nếu bỏ dấu phân cách vẫn ra đúng các chữ số (không đổi chữ số). Không parse được thì ném `ExtractionUnparseable`. Ngày không hợp lệ cũng vậy.

### 5.5 Tra cứu hóa đơn điện tử

- Port `application/ports/einvoice.py`: `EInvoiceVerificationPort.verify(extraction) -> VerificationResult`.
- `VerificationResult.status` có bốn giá trị:
  - `VERIFIED`: tìm thấy hóa đơn, khớp mọi trường so sánh;
  - `MISMATCH`: tìm thấy nhưng có trường lệch, kèm danh sách trường lệch;
  - `NOT_FOUND`;
  - `UNAVAILABLE`: không tra cứu được.
- **`UNAVAILABLE` không bao giờ được coi là hợp lệ**: luôn làm `review_required = true`. `NOT_ELIGIBLE` cho phiếu viết tay (`REPAIR_SLIP_HANDWRITTEN`, không phải hóa đơn điện tử) là trạng thái thứ năm, không làm cần duyệt.
- Khóa tra cứu: `seller_tax_code` + `invoice_symbol` + `invoice_no`. So sánh thêm `issue_date` và `total_amount` (*lựa chọn của Claude*, đúng các trường registry đang có). Thiếu trường khóa thì `NOT_FOUND`, kèm lý do.
- Adapter `infrastructure/einvoice/json_registry.py` đọc `einvoice_registry.json` một lần khi khởi động (đường dẫn qua `EINVOICE_REGISTRY_PATH`); không có file thì luôn trả `UNAVAILABLE`. Ở hệ thống thật, adapter này sẽ thay bằng client tra cứu của cơ quan thuế; thiết kế này không gọi hệ thống thật nào.
- Nhờ bước tra cứu, loại giả mạo `UNKNOWN_TAX_CODE` có bộ phát hiện: bộ chấm điểm đưa loại này vào metric an toàn (5.8).

### 5.6 `field_confidence`: tỷ lệ đúng đã đo

**Định nghĩa (Thien chốt 10/12):** `field_confidence[f]` là tỷ lệ đúng của trường `f` mà bộ chấm điểm đo được trên tập hiệu chỉnh, với cùng model, cùng digest, cùng phiên bản prompt, trong cùng **tình huống kiểm tra**. Không dùng điểm do LLM tự khai.

**Tình huống kiểm tra của một trường** (hàm thuần trong `domain`, *lựa chọn của Claude*):

| Tình huống | Ý nghĩa |
| --- | --- |
| `MISSING` | Model trả `null` hoặc rỗng |
| `FLAGGED` | Trường có tên trong ít nhất một finding của `validate()`, hoặc lệch khi tra cứu HĐĐT |
| `CROSS_CHECKED` | Trường tham gia ít nhất một kiểm tra chéo đã chạy và qua: số học dòng, tổng dòng, thuế, tổng, chữ↔số, khớp HĐĐT |
| `FORMAT_ONLY` | Chỉ có kiểm tra định dạng đã chạy và qua (ký hiệu, MST) |
| `UNCHECKED` | Không có kiểm tra nào chạm tới trường (ví dụ `buyer_name`) |

Bảng ánh xạ "kiểm tra nào chạm trường nào" đặt cạnh `validate()` trong domain và được unit test.

**Bảng độ tin cậy:**

- Lệnh `python -m evals.ocr calibrate` chạy trên kết quả chấm điểm tập hiệu chỉnh (300 hóa đơn). Chia đôi tất định theo chỉ số `doc_id`: số chẵn để dựng bảng, số lẻ giữ lại.
- Mỗi ô (`trường`, `tình huống`) lưu `n` và `hits`. Giá trị trả ra là `(hits + 1) / (n + 2)` (làm trơn Laplace, để ô ít mẫu không ra 0 hay 1 tuyệt đối). Ô có `n < 20` thì dùng giá trị gộp của trường đó qua mọi tình huống (*lựa chọn của Claude*).
- Bảng là file JSON có version, đi kèm wheel (đường dẫn do builder chọn, ví dụ `src/insurbank_ai/resources/confidence/`). File ghi `model`, `model_digest`, `prompt_version`, `dataset_version`, ngày dựng và giá trị ECE.
- Lúc chạy, nếu không có bảng khớp model, digest và prompt của lần đọc, `field_confidence` là map toàn `null` và kết quả ghi `confidence_table: null`. Áp dụng cho 4b-instruct chạy CPU, hoặc Gemini trước khi có key.

**ECE:**

- Đo trên nửa giữ lại, 10 khoảng chia đều, trên mọi cặp (tài liệu, trường trọng yếu).
- Báo cáo ghi ECE tổng và bảng độ tin cậy theo khoảng.
- Không phải cổng CI, vì cần LLM thật. Mục tiêu ghi ở 6.1.

**`review_required` ở tuần 6** chưa dùng ngưỡng độ tin cậy (để tuần 7). Giá trị là `true` khi có ít nhất một finding, hoặc tra cứu HĐĐT khác `VERIFIED` / `NOT_ELIGIBLE`. Kèm `review_reasons` là danh sách mã.

### 5.7 Job bất đồng bộ

**Bảng `ocr_job`** (Alembic migration đầu tiên của `ai_db`; builder chọn tên cột cụ thể, nhưng giữ các bất biến sau):

| Cột | Ghi chú |
| --- | --- |
| `id` UUID | UUIDv7 sinh ở ứng dụng qua port `IdGenerator` |
| `client_id` VARCHAR, `subject` VARCHAR | Lấy từ JWT: `azp` và `sub`. Chủ sở hữu job là **cặp** (`client_id`, `subject`) |
| `invoice_type` VARCHAR + CHECK | `HOSPITAL`, `GARAGE`, `REPAIR_SLIP_HANDWRITTEN` |
| `image_sha256` CHAR(64) | |
| `data_class` VARCHAR + CHECK | `SYNTHETIC`, `UNMARKED` |
| `image` BYTEA NULL | Tối đa 5 MB; về `NULL` khi job kết thúc |
| `status` VARCHAR + CHECK | `PENDING`, `PROCESSING`, `SUCCEEDED`, `FAILED` |
| `attempts` INT | CHECK `0..3` |
| `lease_token` UUID NULL, `locked_until` TIMESTAMPTZ NULL | Hạn giữ khi `PROCESSING`; thời điểm sớm nhất được thử lại khi `PENDING` |
| `failure_reason` VARCHAR NULL | CHECK: `FAILED` thì bắt buộc có |
| `result` JSONB NULL, `raw_output` TEXT NULL | CHECK: `SUCCEEDED` thì `result` bắt buộc có |
| `extractor_id`, `model`, `model_digest`, `prompt_version`, `fallback_reason` | Để kiểm toán; giữ lại kể cả sau khi dọn dữ liệu |
| `created_at`, `updated_at`, `completed_at`, `purged_at` TIMESTAMPTZ | |

- **Chống tạo job trùng:** partial unique index trên (`client_id`, `subject`, `invoice_type`, `image_sha256`) với điều kiện `status <> 'FAILED' AND purged_at IS NULL`, cùng ý tưởng với `uq_payment_active_per_installment` của Payment. Gửi lại cùng ảnh thì trả job đang có. Ảnh từng `FAILED`, hoặc có job đã bị dọn (5.7, dọn dữ liệu), thì được tạo job mới; nếu không, client sẽ nhận mãi một job rỗng. Insert bị vi phạm unique (hai request đồng thời) thì đọc lại và trả job kia.
- **Nhận job (TX1):** chọn một job `PENDING` có `locked_until` rỗng hoặc đã qua, hoặc `PROCESSING` đã hết hạn giữ, còn `attempts < 3`, theo `created_at`, bằng `FOR UPDATE SKIP LOCKED LIMIT 1`. Đặt `PROCESSING`, `attempts + 1`, `lease_token` mới, `locked_until = bây giờ + thời gian giữ`. Thời gian giữ lớn hơn tổng timeout Gemini + Ollama. Thời điểm hiện tại lấy từ `Clock` được inject và truyền vào câu SQL.
- **Ghi kết quả (TX2):** `UPDATE ... WHERE id = ? AND lease_token = ?`. Nếu không có hàng nào được cập nhật, tức worker đã mất hạn giữ, thì bỏ kết quả và log WARN. Khi thành công: `SUCCEEDED`, ghi `result` và `raw_output`, xóa `image`.
- **Model không trả lời được** (`ExtractorUnavailable` ở bước cuối của chuỗi): còn lượt thì về `PENDING` với `locked_until = bây giờ + backoff` (*lựa chọn của Claude*: 30 s rồi 2 phút); hết lượt thì `FAILED` / `EXTRACTORS_UNAVAILABLE`.
- **Job hết hạn giữ khi `attempts = 3`:** bước dọn chuyển sang `FAILED` / `ATTEMPTS_EXHAUSTED`.
- **Worker:** một tác vụ asyncio chạy trong lifespan của FastAPI. Hỏi DB theo chu kỳ (*lựa chọn của Claude*: 2 s khi rảnh), xử lý đồng thời tối đa `OCR_WORKER_CONCURRENCY` job (mặc định 1, vì Ollama ngốn CPU/GPU). Nhiều bản service chạy song song vẫn đúng nhờ `SKIP LOCKED`. Gọi model nằm **ngoài** mọi transaction.
- **Dọn dữ liệu:** mỗi giờ một lần, job đã kết thúc quá 7 ngày bị xóa `result`, `raw_output`, `image` và ghi `purged_at`; metadata kiểm toán và hash được giữ. Lý do (*lựa chọn của Claude*): kết quả chứa tên và CCCD người mua; AI Service không phải hệ thống lưu trữ chính, hồ sơ bồi thường bên Java mới là nơi lưu lâu dài.

**`result` JSONB** chứa:

- `extraction` (schema 2);
- `findings` (`code`, `field`, `expected`, `actual`);
- `verification` (`status`, `mismatched_fields`);
- `field_confidence` (map, giá trị có thể `null`), `confidence_table` (định danh bảng hoặc `null`);
- `review_required`, `review_reasons`.

### 5.8 API và hợp đồng OpenAPI

- `POST /v1/ocr/invoices`, multipart với hai phần:
  - `image`: PNG hoặc JPEG, tối đa 5 MB;
  - `invoiceType`.

  Trả `202` với body `{jobId, status}`, header `Location: /v1/ocr/jobs/{jobId}` và `Retry-After: 5`. Gửi trùng ảnh thì trả `202` với job đang có.

  Lỗi: `413` ảnh quá lớn, `415` sai định dạng, `422` `invoiceType` sai. Tất cả theo RFC 9457.
- `GET /v1/ocr/jobs/{jobId}`: trả `200` với `jobId`, `status`, `createdAt`, `completedAt`, `failureReason`, `result` (khi `SUCCEEDED`), `extractor` (`provider`, `model`, `modelDigest`, `promptVersion`, `fallbackReason`).
  - Job của chủ sở hữu khác hoặc không tồn tại trả **`404`**, không trả 403, để không lộ việc job có tồn tại (chống IDOR).
  - **Chủ sở hữu là cặp (`azp`, `sub`)**, không chỉ `azp` (*lựa chọn của Claude*). Lý do: Gateway đang mở `/ai/**` (StripPrefix=1), nên người dùng cuối cũng gọi tới được. Nếu chỉ dùng `azp`, mọi người dùng chung một app sẽ xem được job của nhau. Với token service-to-service (client credentials), `sub` là tài khoản dịch vụ, nên cách này đúng cho cả hai kiểu gọi. Tuần 6 không thêm kiểm tra scope/role.
  - `Location` là đường dẫn tương đối theo service (`/v1/ocr/jobs/{jobId}`); gọi qua Gateway thì client tự thêm tiền tố `/ai`. Ghi rõ trong OpenAPI.
  - Job đã dọn trả `200` với `status` cũ và `result: null`, kèm `purgedAt`.
- **Xác thực:** AI Service kiểm JWT như Payment (resource server, `JWT_ISSUER_URI`, khóa lấy từ JWKS của issuer). Builder chọn thư viện (ví dụ `pyjwt[crypto]`). Test dùng khóa sinh tại chỗ, không cần Keycloak. `/health` không cần xác thực.
- **Cập nhật `contracts/openapi/ai-service.yaml`:**
  - schema `InvoiceExtraction` theo schema 2 (thêm `invoice_symbol`, `subtotal`, `vat_amount`, `amount_in_words`, `vat_rate` trong dòng hàng, `REPAIR_SLIP_HANDWRITTEN`);
  - thêm `OcrJob`, `Finding`, `Verification`;
  - `field_confidence` mô tả là tỷ lệ đúng đã đo, có thể `null`.
- **Tiền trong JSON là chuỗi thập phân** (ví dụ `"16300000"`, pattern `^\d{1,17}(\.\d{1,2})?$`), không phải number (*lựa chọn của Claude*): không client nào phải parse tiền thành số thực. Phía Java đọc thẳng thành `BigDecimal`. Schema `InvoiceExtraction` cũng là body của `/v1/claims/assess` (chưa hiện thực), nên endpoint đó đổi theo trong cùng PR; `remainingLimit` của nó cũng chuyển sang chuỗi thập phân cho nhất quán.
- **Cập nhật `docs/architecture.md`:** sơ đồ tuần tự đổi từ gọi OCR đồng bộ sang POST rồi GET kết quả.

### 5.9 Bộ chấm điểm

- `--extractor` nhận thêm `gemini` và `ollama`. Adapter được dựng từ biến môi trường như runtime. Test gọi model thật mang marker `evals`.
- **Tiền bằng chữ chấm theo giá trị:** `amount_in_words` được tính đúng nếu `parse_words` của hai bên ra cùng số. Độ đúng nguyên văn vẫn báo thành một dòng riêng. Đổi định nghĩa này phải ghi trong `evals/README.md` và trong PR (TK5 mục 5.8).
- **Thêm bước tra cứu HĐĐT** vào runner. `UNKNOWN_TAX_CODE` thành loại phát hiện được trong metric an toàn (đổi `WEEK5_DETECTABLE` thành một tập theo tuần, hoặc thêm `WEEK6_DETECTABLE`; builder chọn). `DUPLICATE_INVOICE_NO` vẫn là "chưa có bộ phát hiện".
- Lệnh `calibrate` (5.6) dựng bảng độ tin cậy và báo ECE.
- **Báo cáo đo model thật:** commit **bản tóm tắt** (Markdown, không kèm `raw_output`) vào `docs/evals/` (*lựa chọn của Claude*). Lý do: đây là bằng chứng cho portfolio, và dữ liệu đều là giả lập. Báo cáo đầy đủ vẫn nằm trong `generated/`, không commit.

### 5.10 Cấu hình (biến môi trường mới hoặc đổi)

- `VISION_PROVIDER`:
  - `gemini`: chuỗi Gemini → Ollama;
  - `ollama`: chỉ Ollama;
  - `fake`: dùng cho test và CI.
- `GEMINI_API_KEY`, `GEMINI_MODEL`, `GEMINI_TIMEOUT_SECONDS`.
- `OLLAMA_BASE_URL`, `OLLAMA_VISION_MODEL` (mặc định đổi thành `qwen3-vl:8b-instruct`), `OLLAMA_VISION_DIGEST`, `OLLAMA_TIMEOUT_SECONDS`, `OLLAMA_NUM_PREDICT`.
- `EINVOICE_REGISTRY_PATH`, `OCR_WORKER_CONCURRENCY`, `OCR_MAX_IMAGE_BYTES`, `OCR_RESULT_RETENTION_DAYS`, `JWT_ISSUER_URI`.
- Cập nhật `.env.example` (không chứa key thật).

## 6. Tiêu chí hoàn thành tuần 6

### 6.1 Bằng số (*lựa chọn của Claude*, Thien có thể đổi)

Đo trên tập hiệu chỉnh 300 hóa đơn, prompt v1 (từ 14/12 là v3, xem 5.4.1 và 5.4.2). Ollama 8b-instruct đo trên GPU Colab.

| Chỉ số | Ollama 8b-instruct | Gemini |
| --- | --- | --- |
| Lỗi extractor | ≤ 1% | ≤ 1% |
| `total_amount` đúng | ≥ 99% | ≥ 99% |
| Sai tiền lọt qua (`total_amount`, `subtotal`, `vat_amount` sai mà bộ kiểm tra im lặng) | 0 | 0 |
| FP trên tài liệu sạch | 0 | 0 |
| `invoice_symbol` đúng | ≥ 95% (spike: 73%) | ≥ 95% |
| ECE trên nửa giữ lại | ≤ 0,05 | ≤ 0,05 |

- Nếu chưa có Gemini key khi xong phần code, cột Gemini ghi "chưa đo". Tuần 6 vẫn xong nếu cột Ollama đạt; chạy đo Gemini là việc tiếp theo ngay khi có key.
- **Nếu Gemini đo xong mà kém Ollama, báo Thien.** Không tự đổi thứ tự chính/dự phòng.
- **Nếu Ollama 8b-instruct trượt mục tiêu** (Thien chốt 10/12): sửa prompt tối đa 2 vòng, mỗi vòng là một phiên bản prompt mới (`ocr_invoice.v2.md`, `v3`) và dựng lại bảng độ tin cậy. Vẫn trượt thì ghi rõ kết quả thật vào báo cáo và đóng tuần 6. PR 5 (endpoint) không chờ kết quả đo.

**Kết quả (14/12/2026, prompt v3, Colab T4):** cột Ollama đạt 5/6 chỉ tiêu: lỗi extractor 0/300, `total_amount` 300/300, FP 0/150, `invoice_symbol` 300/300, ECE 0,0104. **Trượt "lọt qua": 4 tài liệu**, cả 4 là hóa đơn bệnh viện POOR có thuế 0% bị để `subtotal` rỗng, do câu "không chép cùng một số vào cả hai trường" của prompt v3. Hết 2 vòng sửa nên đóng tuần 6 với kết quả này (Thien, 14/12). Cột Gemini: chưa đo với v3. Chi tiết: [`docs/evals/2026-12-ocr-week6.md`](../evals/2026-12-ocr-week6.md).

### 6.2 Test và CI

Mặc định, không Docker hay mạng:

- **Adapter Gemini và Ollama:** dùng `httpx.MockTransport`, kiểm từng dòng của bảng phân loại ở 5.2.
- **Ollama khởi động:** từ chối model có `thinking` hoặc digest khác giá trị ghim.
- **Cổng dữ liệu giả lập:**
  - ảnh không nhãn: transport Gemini nhận **0 request**, kể cả khi Ollama lỗi;
  - adapter Gemini tự chặn khi gọi thẳng với ảnh không nhãn.
- **Ranh giới parse:** số có dấu phân cách, ngày sai, JSON bị cắt.
- **Tình huống kiểm tra và tra bảng độ tin cậy:** gồm trường hợp bảng không khớp thì trả `null`.
- **ECE:** tính trên dữ liệu dựng tay có kết quả biết trước.
- **Tra cứu HĐĐT:** đủ năm trạng thái; `UNAVAILABLE` luôn làm `review_required`.
- **API:** dùng repository giả. Kiểm 202, trả lại job đang có khi gửi trùng, 404 với job của client khác, 413/415/422, JWT sai thì 401.

`integration` (Testcontainers PostgreSQL 16 + pgvector):

- Alembic migrate từ DB trống lên mới nhất.
- **Đồng thời:** 4 worker, 20 job, mỗi job được ghi kết quả đúng một lần.
- **Hết hạn giữ:** worker A nhận job rồi treo; worker B nhận lại sau khi hết hạn; kết quả muộn của A bị bỏ qua vì `lease_token` không khớp.
- **Unique một phần:** hai insert đồng thời cùng ảnh ra một job; ảnh từng `FAILED` được tạo job mới.
- **Dọn dữ liệu:** job quá 7 ngày được xóa nội dung, giữ metadata.

`evals` (LLM thật, chạy tay):

- golden 12 và hiệu chỉnh 300 cho từng model;
- `calibrate`.

CI: workflow `ai-ci.yml` thêm job `integration` nếu Docker có sẵn trên runner GitHub; builder kiểm tra workflow hiện có.

### 6.3 Tài liệu

- **ADR mới** (số tiếp theo, ví dụ ADR-0016), trạng thái `Supersedes ADR-0009`:
  - Gemini chính, Qwen3-VL 8b-instruct dự phòng, ghim digest, chặn thinking;
  - gọi bằng `httpx` thay LangChain;
  - dự phòng theo tính sẵn sàng;
  - cổng nhãn `SYNTHETIC` thay cho che PII với ảnh, và giới hạn của nó;
  - OCR bất đồng bộ.
- Cập nhật bảng ADR trong `docs/adr/README.md` (tiếng Anh).
- `evals/README.md`: định nghĩa chấm chữ theo giá trị, `calibrate`, ECE.
- `services/ai-intelligent-service/README.md` và README gốc (tiếng Anh): cách chạy OCR, cách đo, bảng kết quả tóm tắt kèm câu cảnh báo dữ liệu giả lập.
- `CLAUDE.md` gốc, bất biến 8: sửa thành "chỉ dữ liệu giả lập được gửi lên Gemini free tier; văn bản đi qua `pii/masking`, ảnh phải mang nhãn `SYNTHETIC`" và trỏ tới ADR mới. Sửa trong PR 1, cùng ADR.
- `services/ai-intelligent-service/CLAUDE.md`: thay câu "luôn qua `pii/masking.py`" cho ảnh bằng quy tắc cổng nhãn; thêm quy ước job và Alembic.
- `alembic/README.md`: sửa mô tả cho đúng với migration đầu tiên.

## 7. Quyết định đã chốt

| Ngày | Người | Quyết định |
| --- | --- | --- |
| 10/12/2026 | Thien | Gemini là model chính, Ollama là dự phòng (giữ thứ tự ADR-0009) |
| 10/12/2026 | Thien | Phương án A: dự phòng theo tính sẵn sàng |
| 10/12/2026 | Thien | Endpoint OCR bất đồng bộ: 202 + job lưu trong `ai_db` |
| 10/12/2026 | Thien | Bỏ lần đọc thứ hai (thay mục 10 của TK5), dựa trên số liệu spike |
| 10/12/2026 | Thien | `field_confidence` là tỷ lệ đúng đã đo, do code tra bảng |
| 10/12/2026 | Thien | Theo mọi đề xuất còn lại của Claude trong buổi trao đổi: ảnh không nhãn chỉ đi Ollama và không bao giờ quay sang Gemini; model dự phòng là `qwen3-vl:8b-instruct`; ngưỡng tự duyệt để tuần 7; đọc chéo hai model có thể làm ở tuần 7 |
| 10/12/2026 | Thien | Trượt mục tiêu 6.1: tối đa 2 vòng sửa prompt (phiên bản mới mỗi vòng), sau đó ghi kết quả thật và đóng tuần 6 |
| 10/12/2026 | Thien | Duyệt design doc, kể cả các lựa chọn của Claude ở mục 8 |
| 14/12/2026 | Thien | Vòng sửa 1 sau lần đo R3 đầu tiên (5.4.1): schema gửi model bắt buộc mọi khóa, `free_text_notes` tối đa 500 ký tự, prompt v2, không dùng penalty |
| 14/12/2026 | Thien | Vòng sửa 2 (5.4.2): parser nhận ngày dạng in `DD/MM/YYYY` thay vì ép `format: date` bằng grammar; prompt v3 với quy tắc `subtotal` |
| 14/12/2026 | Thien | Đóng tuần 6 với kết quả v3 (trượt "lọt qua" 4 tài liệu), không làm v4; commit bảng độ tin cậy `qwen3-vl-8b-instruct-v3` |

## 8. Lựa chọn của Claude mà Thien chưa duyệt riêng

Quan trọng nhất, nên đọc kỹ:

- **Gọi bằng `httpx` thay LangChain** (5.2). Khác ADR-0009, có thể gỡ hai dependency LangChain.
- **Tiền trong JSON là chuỗi thập phân** (5.8). Đổi kiểu so với OpenAPI hiện tại (đang là integer); phía Java đọc tiền ở tuần 7.
- **Dọn kết quả sau 7 ngày** (5.7). Java phải lấy kết quả trong thời hạn này.
- **Chấm tiền bằng chữ theo giá trị** (5.9). Đổi định nghĩa metric của tuần 5.
- **Commit bản tóm tắt báo cáo đo** vào `docs/evals/` (5.9).

Các lựa chọn khác:

- `num_predict` 2048; backoff 30 s rồi 2 phút; worker hỏi DB mỗi 2 s, đồng thời 1 job.
- Năm tình huống kiểm tra; làm trơn Laplace; ô dưới 20 mẫu thì gộp; chia đôi theo `doc_id` chẵn/lẻ.
- Khóa tra cứu HĐĐT và các trường so sánh.
- 404 thay cho 403 với job của chủ sở hữu khác; chủ sở hữu là cặp (`azp`, `sub`).
- Job đã dọn không chặn việc gửi lại cùng ảnh.
- `Location` tương đối theo service.
- 401/403 từ Gemini cũng kích hoạt dự phòng.
- Ảnh tối đa 5 MB.
- Con số mục tiêu ở 6.1.

## 9. Để người xây dựng tự quyết

- Tên module và file cụ thể trong `infrastructure/`, miễn giữ ranh giới hexagonal.
- Thư viện JWT, cách dựng Alembic async (`asyncpg`), cách viết repository (SQLAlchemy Core hay ORM).
- Có tắt thinking của Gemini hay không (đo rồi chọn, ghi vào báo cáo).
- Đường dẫn và định dạng file bảng độ tin cậy.
- Cách đổi `WEEK5_DETECTABLE` sang tập theo tuần.
- Câu chữ cụ thể của prompt, miễn đủ các yêu cầu ở 5.4.
- Tên cột cụ thể của `ocr_job`, miễn giữ các CHECK và index ở 5.7.

## 10. Chia PR (gợi ý)

1. `docs`: ADR mới thay ADR-0009 và design doc này.
2. `feat(ai)`: model biên + prompt v1 + adapter Ollama và Gemini + cổng nhãn + chuỗi dự phòng; bộ chấm điểm nhận `--extractor gemini|ollama`. Unit test bằng `MockTransport`.
3. `feat(ai)`: `EInvoiceVerificationPort` + adapter JSON; runner thêm bước tra cứu; chấm tiền bằng chữ theo giá trị.
4. `feat(ai)`: tình huống kiểm tra, bảng độ tin cậy, lệnh `calibrate`, ECE. Chạy đo trên Colab và AI Studio, commit bản tóm tắt.
5. `feat(ai)`: Alembic + `ocr_job` + worker + API + JWT + OpenAPI + `architecture.md` + README; integration test.

PR 2 đến PR 4 không cần DB. PR 5 dùng `FallbackVisionExtractor` và `EInvoiceVerificationPort` qua port, nên có thể làm song song với PR 4 sau khi PR 3 xong.

## 11. Chuyển sang tuần 7

- Ngưỡng tự duyệt dựa trên `field_confidence` và `review_required`.
- Có thể thêm đọc chéo hai model làm tín hiệu tin cậy độc lập (phương án B).
- Java Claim API gọi OCR (POST rồi GET), lưu kết quả vào hồ sơ bồi thường.
- `DUPLICATE_INVOICE_NO` trong Fraud Score; RAG thẩm định.
- Đo Gemini với prompt v3 (thinking tắt và bật) để điền cột Gemini của 6.1.
- Nếu sửa tiếp prompt (v4): quy tắc `subtotal` cho hóa đơn thuế 0%, đo trên bộ hiệu chỉnh sinh bằng seed mới (`docs/evals/2026-12-ocr-week6.md`).
