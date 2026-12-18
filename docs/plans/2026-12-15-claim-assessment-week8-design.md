# Thẩm định bồi thường tuần 8: code tính tiền, LLM phân loại dòng, tìm kiếm lai

- **Ngày:** 15/12/2026
- **Trạng thái:** Thien giao Claude tự chia việc ("không cần đúng plan"); các lựa chọn của Claude ghi *Claude chọn*.
- **Đầu vào:** [thiết kế tuần 7](2026-12-15-claim-assessment-design.md) (chia tuần, D1–D5), [ADR-0010](../adr/0010-deterministic-fraud-score.md), [ADR-0016](../adr/0016-vision-ocr-fallback-and-async.md), [`claim-mock-data.md`](../claim-mock-data.md), [`golden_cases.json`](../../mock-data/claims/golden_cases.json), quy tắc [`SK-2026.1`](../../mock-data/policy-rules/SK-2026.1.md) và [`XE-2026.1`](../../mock-data/policy-rules/XE-2026.1.md).

## 1. Ý chính

Mười hai kết quả kỳ vọng của golden đều suy ra được bằng code từ bốn nguồn: hóa đơn OCR, bảng quyền lợi của phiên bản quy tắc, các tín hiệu Fraud Score và dữ kiện Java gửi sang (hạn mức đã dùng, nồng độ cồn...). Ví dụ:

- M1: 16.300.000 − khấu trừ 500.000 = 15.800.000.
- H2: (1.950.000 − thực phẩm chức năng 850.000) × 80% = 880.000.
- E2: hạn mức còn 8.000.000.

Chỉ có hai việc cần đọc hiểu ngôn ngữ:

1. Dòng nào thuộc loại trừ ("Thực phẩm chức năng tăng sức đề kháng" → SK-5.1).
2. Dòng không in mã danh mục là mặt hàng nào ("Đèn pha" trên phiếu viết tay → `AUTO-HEAD-VIOS`).

Ngoài ra LLM góp tối đa 10 điểm tường thuật (ADR-0010).

**Vì vậy LLM chỉ trả về phân loại dòng và điểm tường thuật. Schema đầu ra của LLM không có trường số tiền hay quyết định nào.** Mọi số tiền, quyết định và điều khoản trích dẫn do code tính. LLM bị chèn chỉ thị (E3) cũng không có chỗ nào để đổi số tiền.

## 2. Chia việc tuần 8 (*Claude chọn*)

| PR | Nội dung | Phụ thuộc |
| --- | --- | --- |
| 8a `feat/ai-claim-assessment-core` | Bảng quyền lợi có phiên bản, tính tiền, quyết định, điều khoản trích dẫn, hậu kiểm đề xuất LLM, use case thẩm định với port LLM và port tra cứu. Test chấp nhận trên 12 ca golden với LLM giả trả đáp án | Không (chạy mặc định, không Docker, không LLM) |
| 8b | Che PII; `ChatLLMPort` + adapter Ollama/Gemini (cổng giả lập như ADR-0016); prompt `claim_audit.v1`; Alembic `0003` `claim_assessments`; `POST /v1/claims/assess`, `GET /v1/claims/assessments/{id}`, OpenAPI; eval golden với LLM thật (marker `evals`) | 8a |
| 8c | Port embedding, adapter Ollama `bge-m3`, bảng embedding, tìm kiếm lai RRF, so với mốc tuần 7 | **D5**: Thien đồng ý tải `bge-m3`. Code và test viết được trước, phép đo cần model |

## 3. Phân vai

| Việc | Ai làm | Ghi chú |
| --- | --- | --- |
| Đọc ảnh | Vision LLM (tuần 5–6) | Kết quả kèm độ tin cậy đã hiệu chỉnh |
| Cổng độ tin cậy OCR (E1) | Code | `total_amount` thiếu hoặc độ tin cậy < 0,9 thì dừng |
| Tra điều khoản | Code (tra cứu từ vựng, tuần 8c thêm vector) | Lọc cứng theo phiên bản |
| Phân loại dòng: mã danh mục, điều khoản loại trừ | **LLM đề xuất**, code hậu kiểm | Chọn trong danh sách đóng |
| Điểm tường thuật 0–10 | **LLM đề xuất** | Bị chặn 10 (ADR-0010) |
| Fraud Score, định tuyến | Code (`domain/fraud.py`) | |
| Loại trừ toàn hồ sơ (cồn, bằng lái) | Code, từ dữ kiện có cấu trúc | |
| Số tiền, quyết định, điều khoản trích dẫn | Code | |
| Thư gửi khách | Code (mẫu theo quyết định) | Không bao giờ dùng chữ "gian lận" |
| Trừ hạn mức, chi tiền | Java (tuần 9) | AI chỉ đề xuất |

## 4. Bảng quyền lợi có phiên bản (`domain/policy/benefits.py`)

- Mỗi phiên bản quy tắc có một bảng máy đọc được. Mỗi con số mang theo mã điều khoản nguồn của nó.
  - `SK-2026.1`:
    - hạn mức nội trú năm 100.000.000 (SK-4.1);
    - giường 2.000.000/ngày, tối đa 60 ngày (SK-4.1);
    - phẫu thuật 50.000.000/lần (SK-4.2);
    - ngoại trú 1.500.000/lần, đồng chi trả 20% (SK-4.3);
    - loại trừ theo dòng SK-5.1, SK-5.2, SK-5.3.
  - `XE-2026.1`:
    - phạm vi XE-2.1;
    - khấu trừ 500.000/vụ (XE-3.1);
    - loại trừ toàn hồ sơ XE-5.1 (cồn), XE-5.2 (bằng lái);
    - loại trừ theo dòng XE-5.4 (hao mòn).
- Mã danh mục quyết định hạng mục:
  - `MED-ROOM-STD` là giường;
  - `MED-APPX-LAP`, `MED-DISC-SURG` là phẫu thuật;
  - còn lại là chi phí khác.
- Ánh xạ tín hiệu → điều khoản nằm trong cùng bảng, vì mã điều khoản thuộc về phiên bản:

  | Tín hiệu | SK-2026.1 | XE-2026.1 |
  | --- | --- | --- |
  | `DUP_INVOICE`, `IMAGE_NEAR_DUP` | SK-6.2 | |
  | `EINVOICE_MISMATCH`, `LOOKUP_FAIL` | SK-6.1 | |
  | `PRICE_INFLATION` | SK-6.3 | |
  | `EARLY_CLAIM` | SK-3.1 | |
  | `DATE_INCONSISTENT` | SK-3.1 | XE-5.3 |
  | `PHOTO_META_MISMATCH` | | XE-5.3 |
  | `PLATE_MISMATCH` | | XE-6.1 |
  | `NON_PARTNER_NO_SURVEY` | | XE-4.1 |
  | `NEAR_LIMIT` | điều khoản của hạng mục sát trần | |

- **Test chống lệch văn bản:** mỗi con số trong bảng phải xuất hiện nguyên văn trong điều khoản nguồn của nó trong `mock-data/policy-rules/*.md` (VD "100.000.000" trong SK-4.1, "20%" trong SK-4.3). Sửa quy tắc mà quên sửa bảng thì test đỏ.
- Phiên bản không có bảng thì không thẩm định tự động (`UnknownProductVersion`).

## 5. Tính tiền (thuần code, `domain/claim/`)

Tiền là `Decimal` đồng, làm tròn nửa lên tới đồng.

- **Số yêu cầu** (`claimed_amount`): tổng tiền in trên hóa đơn.
- **Số được xét** (`covered_amount`): phần chi phí thuộc phạm vi bảo hiểm sau loại trừ, trần và hạn mức, **trước** chia sẻ chi phí. Thứ tự:
  1. Dòng thuộc loại trừ (LLM đề xuất, đã qua hậu kiểm) được 0.
  2. Trần theo dòng:
     - giường: `min(số tiền, 2.000.000 × min(số ngày, 60))`;
     - phẫu thuật: `min(số tiền, 50.000.000)`.
  3. Cộng thuế GTGT theo nhóm thuế suất trên phần được xét (cùng hàm `vat_amount` của tuần 5; dịch vụ y tế KCT nên thuế bằng 0).
  4. Trần theo hồ sơ:
     - ngoại trú: `min(·, 1.500.000)`;
     - nội trú: `min(·, hạn mức năm − đã dùng)`, trong đó "đã dùng" do Java gửi, không gửi thì coi là 0.
  5. Không vượt tổng in: `min(·, claimed_amount)`.
- **Số đề xuất chi** (`approved_amount`) = số được xét sau chia sẻ chi phí:
  - ngoại trú × 80% (đồng chi trả 20%);
  - xe trừ 500.000 khấu trừ, không âm;
  - nội trú không chia sẻ chi phí.
- **Hạng mục** (*Claude chọn*):
  - nội trú khi có dòng giường hoặc `service_end > service_start`;
  - còn lại sức khỏe là ngoại trú.
- **Quyết định theo số tiền:**
  - `covered == claimed` → `APPROVE`;
  - `0 < covered < claimed` → `PARTIAL`;
  - `covered == 0` → `REJECT`.

  Đồng chi trả và khấu trừ không làm hồ sơ thành `PARTIAL`: M1 được 15.800.000 trên 16.300.000 mà vẫn là `APPROVE`, đúng golden. `PARTIAL` nghĩa là có chi phí khách yêu cầu nhưng không thuộc phạm vi (H2, E2).
- **`NEAR_LIMIT`** chỉ dùng trần nội trú theo lần: giường/ngày và phẫu thuật/lần. Hai loại trần **không** tính:
  - Trần ngoại trú/lần: trần nhỏ nên hóa đơn khám bình thường hay sát trần. H3 là 1.350.000 trên 1.500.000, đúng 90%, và golden không có tín hiệu này.
  - Hạn mức năm: chạm hạn mức năm là `PARTIAL` bình thường (E2), không phải dấu hiệu.
- **Bất biến kiểm lại sau cùng** (ADR-0010), vi phạm là lỗi lập trình nên ném lỗi:
  - `0 ≤ approved ≤ covered ≤ claimed`;
  - nội trú: `covered ≤ hạn mức còn lại`.

## 6. Quyết định và điều khoản trích dẫn

Thứ tự cổng (dừng ở cổng đầu tiên khớp):

| Bước | Điều kiện | Quyết định | Số tiền | Điều khoản |
| --- | --- | --- | --- | --- |
| 1 | OCR: thiếu `total_amount` hoặc độ tin cậy < 0,9 (*Claude chọn*; độ tin cậy là xác suất đã hiệu chỉnh ở tuần 6) | `MANUAL_REVIEW`, `customer_action = REQUEST_RESUBMIT_IMAGE` | `claimed`, `approved`, `fraud` đều `None` | SK-6.1 / XE-6.1 |
| 2 | Fraud ≥ 60 | `SIU_REFERRAL` | 0 | Chỉ điều khoản của tín hiệu |
| 3 | Loại trừ toàn hồ sơ (cồn > 0 mg/l, không có bằng lái hợp lệ) | `REJECT` | 0 | Điều khoản loại trừ |
| 4 | Đề xuất LLM không dùng được (lỗi, hết giờ, sai hậu kiểm) | `MANUAL_REVIEW`, lý do `LLM_UNAVAILABLE` | `None`: chưa biết dòng nào bị loại trừ thì không đề xuất số | Điều khoản của tín hiệu |
| 5 | Fraud 30–59 | `MANUAL_REVIEW` | Số đề xuất chi; **giữ lại (`None`)** khi có `EARLY_CLAIM` hoặc `DATE_INCONSISTENT` (*Claude chọn*) | Quyền lợi + loại trừ + tín hiệu |
| 6 | Còn lại (< 30) | Theo số tiền ở mục 5 | Số đề xuất chi | Quyền lợi + loại trừ + tín hiệu |

- **Vì sao bước 5 giữ số tiền khi có tín hiệu về thời gian:**
  - Hai tín hiệu này đặt câu hỏi về **điều kiện được bồi thường**. Ví dụ H5 có `EARLY_CLAIM` 34 ngày sau hiệu lực: bệnh có sẵn còn trong thời gian chờ 365 ngày (SK-3.1) hay không thì phải xem hồ sơ bệnh án cũ.
  - Chưa biết có được bồi thường thì không đề xuất số tiền.
  - E3 chỉ bị nghi chèn chỉ thị: điều kiện bồi thường rõ, nên vẫn đề xuất 960.000 cho người duyệt.
  - Cả hai đúng golden.
- **Bước 4:** hồ sơ đã ≥ 60 vẫn là `SIU_REFERRAL` dù LLM lỗi, vì bước 2 đứng trước. Khi LLM lỗi, điểm LLM bằng 0 và không có mã phân loại, nên Fraud Score chỉ có phần quy tắc.
- **Điều khoản trích dẫn:**
  - tập các điều khoản gắn với một **lý do** do code sinh: hạng mục quyền lợi đã dùng, trần đã áp, loại trừ đã áp, tín hiệu theo bảng ở mục 4;
  - xe được xét có XE-2.1, áp khấu trừ có XE-3.1;
  - sắp xếp, không trùng.
- **LLM không tự thêm điều khoản trích dẫn.** Điều khoản loại trừ LLM chọn cho một dòng chỉ được trích khi qua hậu kiểm và thực sự loại dòng đó.

## 7. Bước LLM: đề xuất phân loại (`ClaimAuditPort`)

- **Port** (`application/ports/claim_audit.py`): `async propose(context: AuditContext) -> AuditProposal`. Lỗi là `AuditUnavailable`.
  - Tuần 8a: hiện thực giả cho test.
  - Tuần 8b: hiện thực bằng `ChatLLMPort` + prompt `claim_audit`.
- **`AuditContext`**:
  - dòng hóa đơn: chỉ số, mô tả, mã in sẵn, đơn vị, số lượng, đơn giá;
  - chẩn đoán hoặc mô tả hư hỏng; ghi chú tự do;
  - điều khoản trong ngữ cảnh;
  - danh sách đóng mã danh mục (bảng giá cùng nghiệp vụ), kèm đơn vị tính của từng mã (thêm ở 8b);
  - hãng, dòng, đời xe trên hợp đồng, chỉ hồ sơ xe (thêm ở 8b): không phải PII, giúp gán mã phụ tùng cho phiếu viết tay;
  - danh sách đóng điều khoản loại trừ theo dòng;
  - `data_class` của ảnh gốc, để adapter 8b chọn Gemini hay chỉ Ollama.
  - **Không** chứa người mua, CCCD, biển số, MST.
- **Ngữ cảnh điều khoản** (*Claude chọn*):
  - mọi điều khoản loại trừ theo dòng của phiên bản, vì danh sách đóng phải hiện đủ thì LLM mới chọn được;
  - hợp với kết quả tra cứu (`ClauseRetrieverPort`) cho từng dòng và cho chẩn đoán, top 3 mỗi câu, bỏ trùng, tối đa 8.

  Tra cứu bổ sung văn bản cho phần giải thích và được đo riêng (mục 9). Danh sách loại trừ luôn nhỏ, vì nó theo sản phẩm chứ không theo kích thước corpus.
- **`AuditProposal`**:
  - `lines`: mỗi dòng một mục gồm `index`, `item_code | None`, `exclusion_clause_id | None`, `reason`;
  - `narrative_points` (số nguyên);
  - `narrative_reason`.
- **Hậu kiểm** (`domain/claim/proposal.py`, thuần). Đề xuất bị từ chối cả gói, sang bước 4, khi:
  - thiếu dòng hoặc thừa dòng, hoặc chỉ số trùng;
  - mã danh mục ngoài danh sách đóng;
  - điều khoản loại trừ ngoài danh sách đóng;
  - `narrative_points` ngoài [0, 10].

  Mã danh mục đề xuất chỉ dùng cho dòng **không** in mã (quy tắc tuần 7: mã in sẵn luôn thắng).
- Chống chèn chỉ thị có bốn lớp:
  1. dữ liệu hóa đơn bọc `<untrusted_invoice_data>` (8b);
  2. schema đầu ra không có trường tiền;
  3. hậu kiểm danh sách đóng;
  4. regex `PROMPT_INJECTION` của Fraud Score.

## 8. Use case `AssessClaim` (`application/claim/assess_claim.py`)

- **Đầu vào** `AssessClaimCommand`, tự kiểm tra trong constructor:
  - `claim_id`, `product_version`;
  - kết quả OCR: `InvoiceExtraction`, findings, trạng thái tra cứu HĐĐT, độ tin cậy `total_amount`, `data_class`;
  - dữ kiện hợp đồng: thời điểm hiệu lực có múi giờ, biển số, hạn mức nội trú đã dùng;
  - dữ kiện sự cố: ngày sự cố khai báo, ngày EXIF, nồng độ cồn, bằng lái hợp lệ, garage liên kết, giám định trước sửa;
  - dữ kiện lịch sử: claim trùng hóa đơn, độ giống pHash, `BehaviorFeatures`.

  Tuần 10 Java gửi các dữ kiện này. Tuần 8b API nhận chúng cùng `ocr_job_id`.
- **Luồng:**
  1. Cổng OCR.
  2. Tra điều khoản.
  3. `ClaimAuditPort.propose`, có hạn thời gian; lỗi thì sang bước 4 ở mục 6.
  4. Hậu kiểm đề xuất.
  5. Tính tiền theo dòng; mức dùng hạng mục cho `NEAR_LIMIT`.
  6. `assess_fraud`.
  7. Quyết định và trích dẫn.
  8. Thư gửi khách.
- **Kết quả** `ClaimAssessment`:
  - `decision`, `claimed_amount`, `covered_amount`, `approved_amount`;
  - `fraud: FraudResult | None`;
  - `reasons`: mã, điều khoản, bằng chứng;
  - `cited_clauses`;
  - `lines`: số yêu cầu, số được xét, mã dùng và nguồn mã, điều khoản loại trừ;
  - `customer_action`, `customer_message`;
  - `audit`: model, prompt version, trạng thái đề xuất, các điều khoản đã đưa vào ngữ cảnh kèm phiên bản.
- Không ghi DB ở 8a. Bảng `claim_assessments` thuộc 8b.

## 9. Test

- **Đơn vị:**
  - bảng quyền lợi khớp văn bản điều khoản;
  - từng trần ở biên (giường 2.000.000 và 2.000.001/ngày, 60 và 61 ngày, phẫu thuật 50.000.000, ngoại trú 1.500.000, hạn mức còn 0);
  - đồng chi trả làm tròn;
  - khấu trừ lớn hơn số được xét thì 0;
  - từng nhánh hậu kiểm;
  - từng cổng ở mục 6;
  - bất biến tiền.
- **Golden (chạy mặc định):** `tests/unit/application/test_assess_claim_golden.py`, 12 ca.
  - Port LLM giả trả **đáp án**:
    - H2 dòng 4 → SK-5.1;
    - M3 dòng 0 → `AUTO-HEAD-VIOS`;
    - điểm tường thuật H4, H5, M2 = 5;
    - còn lại để trống.
  - Port tra cứu giả trả rỗng (ngữ cảnh chỉ còn danh sách loại trừ).
  - Kỳ vọng:
    - đúng `decision`, `claimed_amount`, `approved_amount` (H5, E1 là `None`) và `fraud_score`;
    - `customer_action` của E1;
    - **điều khoản golden ⊆ điều khoản trích dẫn**: golden ghi điều khoản chính; code có thể trích thêm, VD H5 thêm SK-4.1 vì có tiền giường.
  - Như tuần 7: test chứng minh phần code, không chứng minh LLM. Ghi rõ trong docstring.
  - Dữ kiện ca dùng chung với test Fraud Score: chuyển `FACTS` sang module hỗ trợ test, không chép lại.
- **Eval với LLM thật (8b, marker `evals`):** cùng 12 ca qua Ollama/Gemini. Ghi:
  - số ca đúng quyết định;
  - đúng số tiền;
  - đề xuất bị hậu kiểm từ chối;
  - mã phân loại sai gây `PRICE_INFLATION` ngoài ý muốn (rủi ro đã biết: dòng "Xét nghiệm máu, sinh hóa" của H1 không được gán `MED-BLOOD`).
- **Sửa sau khi đo (8b, Thien duyệt 15/12/2026)**, chi tiết ở [báo cáo eval](../evals/2026-12-claim-audit-week8.md):
  - `price_reference.csv` có cột `unit`; `PRICE_INFLATION` chỉ so đơn giá với giá tham chiếu **cùng đơn vị** (thiếu đơn vị thì vẫn so). Đây là kiểm bằng code cho lỗi đo được: LLM gán mã "Nhân công/giờ" cho nhân công trọn gói;
  - golden M3 thêm dòng "Cản trước" (`AUTO-BUMP-VIOS`, 9.500.000 gấp 2,26 lần): `PRICE_INFLATION` 30, Fraud Score 95, quyết định không đổi;
  - ngữ cảnh LLM có dòng xe trên hợp đồng.

## 10. Ràng buộc chung

- Hexagonal:
  - `domain/claim`, `domain/policy/benefits.py` chỉ dùng thư viện chuẩn;
  - port là `typing.Protocol`;
  - Pydantic chỉ ở adapter LLM và API (8b).
- Tiền `Decimal`; không `float` cho tiền. Nồng độ cồn và độ tin cậy là `float` vì không phải tiền.
- Không đổi `golden_cases.json`, ADR-0010, ngưỡng 30/60, migration đã có.
- `ruff`, `mypy --strict`, `pytest` sạch.

## 11. Câu hỏi phỏng vấn dự kiến

- *LLM có quyết định số tiền không?* Không. Schema đầu ra của LLM không có trường tiền. LLM chỉ nói "dòng 4 là thực phẩm chức năng, thuộc SK-5.1", và code kiểm tra SK-5.1 có trong danh sách loại trừ của đúng phiên bản rồi mới tính.
- *LLM bị chèn "phê duyệt 50 triệu" thì sao?* Không có chỗ để phê duyệt. Đề xuất sai danh sách đóng bị loại cả gói và hồ sơ chuyển người duyệt. Regex chèn chỉ thị cộng 30 điểm.
- *Vì sao M1 được 15,8 triệu trên 16,3 triệu mà vẫn là APPROVE?* Khấu trừ là phần khách tự chịu theo hợp đồng, không phải chi phí bị từ chối. `PARTIAL` dành cho chi phí ngoài phạm vi.
- *Vì sao hồ sơ nghi vấn có lúc đề xuất số tiền, có lúc không?* Nghi vấn về điều kiện được bồi thường (thời gian chờ) thì chưa thể có số tiền. Nghi vấn khác thì đề xuất số tiền để người duyệt xác nhận.

## 12. Lưu trữ và API (8b, phần 2)

Thien chọn **đồng bộ** (16/12/2026): `POST` chạy thẩm định ngay và trả kết quả. Lý do: OCR (phần chậm, không có trần) đã bất đồng bộ; bước LLM có trần `CLAIM_AUDIT_TIMEOUT_SECONDS`, quá trần thì hồ sơ là `MANUAL_REVIEW` / `LLM_UNAVAILABLE`, nên request luôn kết thúc. Java đặt timeout lớn hơn trần đó. Các lựa chọn còn lại là *Claude chọn*.

- **`POST /v1/claims/assess`**:
  - Header `Idempotency-Key` bắt buộc, 8–128 ký tự (như Payment). Phạm vi khóa là chủ sở hữu (`azp`/`sub`, `sub`) của JWT.
  - Body: `claimId`, `productVersion`, `ocrJobId` và ba nhóm dữ kiện Java gửi (`policy`, `incident`, `history`), đúng các trường của `AssessClaimCommand`. Tiền là `DecimalAmount`.
  - Hóa đơn, findings, trạng thái HĐĐT, độ tin cậy `total_amount` / `plate_number` và `data_class` lấy từ **job OCR của cùng chủ sở hữu**, không nhận từ client: client không tự khai được độ tin cậy hay nhãn `SYNTHETIC`.
  - Lỗi:
    - job OCR không có hoặc của chủ khác: 422 `CLAIM_OCR_JOB_NOT_FOUND`;
    - job chưa xong: 409 `CLAIM_OCR_JOB_NOT_READY` kèm `Retry-After`;
    - job `FAILED`: 422 `CLAIM_OCR_JOB_FAILED`;
    - job đã dọn: 422 `CLAIM_OCR_RESULT_PURGED`;
    - phiên bản không có bảng quyền lợi: 422 `CLAIM_UNKNOWN_PRODUCT_VERSION`;
    - loại hóa đơn không hợp nghiệp vụ (hóa đơn viện phí cho sản phẩm xe và ngược lại): 422 `CLAIM_INVOICE_TYPE_MISMATCH`;
    - khóa đã dùng cho nội dung khác: 422 `IDEMPOTENCY_KEY_REUSED`.
  - Thành công: 201, `Location: /v1/claims/assessments/{id}`, header `Idempotent-Replayed`.
- **Idempotency**:
  - `request_hash` = SHA-256 của body đã parse, chuẩn hóa (cùng ý với Payment: `"1000"` và `"1000.00"` ra cùng hash).
  - Có bản ghi cùng khóa: cùng hash thì trả bản đã lưu, khác hash thì `IDEMPOTENCY_KEY_REUSED`.
  - Hai request cùng khóa chạy song song đều thẩm định, nhưng unique `(client_id, subject, idempotency_key)` chỉ cho một bản ghi; request thua đọc lại và trả bản đã lưu. Chấp nhận gọi LLM hai lần vì thẩm định không đổi tiền; không dùng khóa Redis cho việc này.
- **Không gọi LLM trong transaction**: đọc job OCR (TX ngắn) → tra điều khoản (TX ngắn) → LLM → `INSERT` (TX ngắn).
- **`GET /v1/claims/assessments/{id}`**: của chủ khác hoặc không tồn tại đều 404 `CLAIM_ASSESSMENT_NOT_FOUND`.
- **Bảng `claim_assessments`** (Alembic `0003`):
  - cột truy vấn được: `claim_id`, `ocr_job_id` (FK `ocr_job`), `product_version`, `decision`, ba số tiền `NUMERIC(19,2)` + `currency`, `fraud_score`, `audit_status`, `model`, `prompt_version`;
  - toàn bộ kết quả (lý do, dòng, điều chỉnh, tín hiệu, thư khách, vết kiểm toán) trong `result` JSONB, tiền là chuỗi thập phân như OCR;
  - CHECK: trạng thái thuộc danh sách, tiền không âm, `approved ≤ covered ≤ claimed`, điểm 0–100.
  - Không dọn sau 7 ngày như OCR: đây là hồ sơ kiểm toán của một đề xuất. Không chứa ảnh, người mua, CCCD, MST.
- **Composition root**:
  - `CHAT_PROVIDER=fake` dựng bộ thẩm định luôn báo LLM không dùng được, nên mọi hồ sơ có số tiền đi sang người duyệt; không có nhánh nào tự chấp nhận đề xuất giả.
  - Model khác thì `build_claim_auditor` + `check_ready()`: model Ollama bị từ chối thì service không khởi động, như vision.
  - Bảng giá đọc từ `PRICE_REFERENCE_PATH` (mặc định `../../mock-data/price_reference.csv`, tương đối với thư mục service như `PROMPTS_DIR`); thiếu file thì không khởi động.

## 13. Embedding và tìm kiếm lai (8c)

D5 xong: Thien đã tải `bge-m3` về Ollama. Các lựa chọn dưới đây là *Claude chọn*.

- **Port `EmbeddingPort`** (`application/ports/embeddings.py`): `model` (tên model, ghi cùng vector) và `async embed(texts) -> list[tuple[float, ...]]`; lỗi mạng, hết giờ, model thiếu là `EmbeddingUnavailableError`.
- **Adapter `OllamaEmbedder`**: `POST /api/embed` với mảng văn bản, `truncate: true`. Kiểm số vector bằng số văn bản và đúng 1024 chiều; sai là lỗi, không lưu vector hỏng. Chỉ Ollama local, không Gemini: câu hỏi lúc chạy là mô tả dòng hóa đơn, không cần gửi ra ngoài để có embedding.
- **Bảng `clause_embeddings`** (Alembic `0004`, kèm `CREATE EXTENSION IF NOT EXISTS vector`):
  - khóa `(chunk_id, model)`, `chunk_id` FK `policy_chunks`; `embedding vector(1024)` (chiều của `bge-m3`; model khác chiều cần migration mới);
  - **không có chỉ mục ANN**: 18 điều khoản thì quét tuần tự là chính xác và nhanh hơn HNSW; HNSW chỉ đáng khi corpus lên hàng chục nghìn đoạn, và nó đổi độ chính xác lấy tốc độ.
- **Nạp embedding**: CLI `python -m insurbank_ai.embed_clauses` tính vector cho điều khoản chưa có vector của model đang cấu hình. Gọi model ngoài transaction, chèn `ON CONFLICT DO NOTHING`; điều khoản bất biến nên vector không bao giờ cũ.
- **Văn bản đem đi embedding**: `tiêu đề + nội dung` của điều khoản; câu hỏi giữ nguyên văn (bge-m3 không cần tiền tố chỉ dẫn).
- **Tra cứu vector**: lọc cứng `product_version` và `model` trong `WHERE`, xếp theo khoảng cách cosine (`<=>`).
- **Tìm kiếm lai** (`application/policy/hybrid_retrieval.py`):
  - mã điều khoản khớp nguyên văn (`EXACT`) luôn đứng đầu, như tuần 7;
  - phần còn lại trộn hai danh sách (full-text, vector), mỗi danh sách lấy tối đa 20 ứng viên, bằng **RRF** `score = Σ 1/(60 + hạng)`. RRF chỉ dùng hạng nên không phải chuẩn hóa hai loại điểm khác thang (`ts_rank_cd` và cosine);
  - embedding lỗi lúc tra thì trả kết quả từ vựng và log cảnh báo: mất Ollama không làm hỏng thẩm định.
- **Chọn bộ tra cứu**: `CLAUSE_RETRIEVAL=lexical|hybrid`. Mặc định giữ `lexical` cho tới khi đo; chỉ đổi mặc định nếu tìm kiếm lai hơn mốc tuần 7 trên 40 câu hỏi, và ghi số đo vào báo cáo.
- **Đo**: `uv run python -m evals.rag run --retriever lexical|vector|hybrid`, cùng 40 câu hỏi, không sửa câu hỏi theo kết quả. Báo cáo `docs/evals/2026-12-clause-retrieval-week8.md`. Bẫy phiên bản: vector luôn trả gần nhất nên "trả về gì đó" sẽ tăng; lọc phiên bản vẫn cứng, nên không bao giờ ra điều khoản của phiên bản khác.
- **Kết quả (16/12/2026)**: mốc từ vựng đo lại hit@1 0,629, recall@3 0,805, MRR@10 0,740; tìm kiếm lai 0,771 / 0,862 / 0,852. Lai thua từ vựng ở câu không dấu (bge-m3 yếu khi bỏ dấu). 12 ca golden không đổi kết quả. Mặc định trong code giữ `lexical` (không phụ thuộc model khi test/CI); `.env.example` bật `hybrid`.
- **Timeout**: lần gọi đầu phải nạp model (3,4 s trên CPU), nên câu hỏi lúc chạy có trần `OLLAMA_EMBED_TIMEOUT_SECONDS` = 5 s, còn chạy lô (CLI, bộ đo) dùng 120 s. Bộ đo khởi động model trước và dừng nếu lỗi, để số của `hybrid` không âm thầm là số của `lexical`.

## 14. Dòng gộp nhiều dịch vụ (8d, 18/12/2026)

Lỗi đo được ở [báo cáo thẩm định tuần 8](../evals/2026-12-claim-audit-week8.md), kiểu lỗi 1: LLM gán mã một xét nghiệm (`MED-BLOOD` 180.000/lần) cho dòng gộp nhiều xét nghiệm cùng đơn vị "lần" (H1 "Xét nghiệm máu, sinh hóa" 1.150.000, H4 "Xét nghiệm NS1, công thức máu" 2.100.000), nên `PRICE_INFLATION` cộng nhầm 15 điểm. Hồ sơ sạch có hai dòng như vậy sẽ chạm 30 và sang người duyệt.

- **Thien chọn sửa bằng code** (18/12/2026), không thêm trường `bundled` cho LLM và không thêm mã gói vào bảng giá:
  - thêm trường cho LLM sẽ cho LLM cách gỡ tới 30 điểm, vượt trần 10 điểm của ADR-0010, và ca E3 (chèn chỉ thị) có thể lợi dụng;
  - mã gói phải bịa giá, số tổ hợp gói lớn, và vẫn phụ thuộc model 4B chọn đúng.
- **Luật** (`domain/fraud.py`, `is_bundled_line`): mô tả có từ hai phần chứa chữ cái, ngăn bởi dấu phẩy (trừ dấu phẩy thập phân như "0,9%"), chấm phẩy, "+" hoặc chữ "và" đứng riêng.
- **Chỉ áp cho dòng không in mã**: mã in sẵn là của chính cơ sở cho dòng đó, vẫn so như cũ. Mã phân loại vẫn dùng để xếp nhóm dòng (giường, phẫu thuật) khi tính tiền; chỉ bước so giá bỏ qua.
- **Đánh đổi đã biết**: luật theo cú pháp, bỏ sót dòng gộp không có dấu ngăn ("Xét nghiệm máu sinh hóa"); dòng gộp thổi giá cũng không còn bị so. Sai về phía bỏ sót tín hiệu, không làm đổi số tiền chi trả.
- **Kiểm chứng**: test chấp nhận phát lại đúng phân loại model đã trả ở tuần 8b cho H1, H4 và kỳ vọng Fraud Score bằng golden (trên code cũ: H1 15 thay vì 0, H4 90 thay vì 75).
