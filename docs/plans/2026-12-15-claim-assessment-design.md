# Thẩm định bồi thường: chia việc tuần 7 trở đi và thiết kế tuần 7

- **Ngày:** 15/12/2026
- **Trạng thái:** Thien giao Claude tự chia việc ("không cần đúng plan"); các lựa chọn của Claude ghi *Claude chọn*.
- **Đầu vào:** [`architecture.md`](../architecture.md) mục 5, [ADR-0010](../adr/0010-deterministic-fraud-score.md), [`claim-mock-data.md`](../claim-mock-data.md), [`golden_cases.json`](../../mock-data/claims/golden_cases.json), báo cáo nghiên cứu `reports/Claim RAG và Fraud Score.md` (không commit).

## 1. Vì sao phải chia lại

Luồng thẩm định ở `architecture.md` mục 5 gồm năm phần, và hiện chưa phần nào có code:

1. Fraud Score (`domain/fraud.py` chưa có).
2. Tra điều khoản (RAG): chưa có bảng `policy_chunks` hay retriever.
3. `POST /v1/claims/assess`: LLM thẩm định từng dòng hóa đơn, code tính tiền, bảng `claim_assessments`.
4. Policy Service: claim, hạn mức đã dùng, trừ hạn mức có khóa theo `policyId`, outbox `ClaimApproved` (migration Policy mới có V1–V4).
5. Payment Service: consume `ClaimApproved`, chi tiền với khóa `claim:{claimId}`.

Năm phần này không làm xong trong một tuần. Thứ tự đi từ trong ra ngoài như quy ước của repo: phần thuần code trước, phần gọi LLM sau, rồi đến Java.

## 2. Chia việc theo tuần (*Claude chọn*)

| Tuần | Nội dung | Demo chạy được sau tuần |
| --- | --- | --- |
| 7 (15–21/12) | **Fraud Score** theo ADR-0010, khớp 11 ca golden có điểm. **Kho điều khoản + tra cứu từ vựng** (mã điều khoản, full-text) có lọc phiên bản, bộ câu hỏi đo truy xuất làm mốc | Tính điểm H3, H4, H5, M2, M3, E3 kèm bằng chứng từng tín hiệu; tra điều khoản theo câu hỏi |
| 8 | Embedding local (`bge-m3` qua Ollama, cần Thien đồng ý tải model) + tìm kiếm lai RRF, so với mốc tuần 7. `ChatLLMPort`, prompt `claim_audit`, `POST /v1/claims/assess`, phân loại dòng vào mã danh mục (nguồn `classified_item_codes`), tính tiền bằng code, hậu kiểm, bảng `claim_assessments`, đo trên 12 ca golden | Báo cáo thẩm định H1, H2, M4, E3 có trích điều khoản |
| 9 | Java: Policy (claim, hạn mức, duyệt claim có khóa, outbox `ClaimApproved`, test đồng thời E2); Payment (consume `ClaimApproved`, chi tiền idempotent) | E2: hai claim đồng thời, chỉ một được trừ hạn mức |
| 10 | Java Claim API gọi OCR + thẩm định; đặc trưng giao dịch tổng hợp cho H5; e2e H1/H5; cross-sell bản gọn | Kịch bản demo 6 phút chạy từ đầu đến cuối |
| 11–12 | DevOps + portfolio (rút từ 4 tuần xuống 2; cần thì thêm tuần 13) | |

Đổi so với roadmap: phần AI kéo dài tới tuần 10 thay vì 8, vì luồng claim phía Java (hạn mức, chi tiền) chưa có tuần nào nhận.

## 3. Quyết định đang chờ Thien (không chặn tuần 7)

| # | Quyết định | Mặc định đến khi Thien chốt | Ảnh hưởng tuần |
| --- | --- | --- | --- |
| D1 | Fraud Score v2 của báo cáo (luật cứng / điểm theo họ có trần / cờ thiếu bằng chứng 0 điểm; `PROMPT_INJECTION` thành cờ định tuyến; `LOOKUP_FAIL` 0 điểm) | Giữ đúng ADR-0010 và kỳ vọng golden hiện tại. v2 là ADR mới, đổi kỳ vọng M3, H4, E3, H5, M2 | 8 |
| D2 | Bỏ "không có lương" khỏi `BEHAVIOR_ANOMALY` (Luật 91/2025: giao dịch ngân hàng là dữ liệu nhạy cảm) | Giữ, vì golden H5 cần đủ 20 điểm | 7 (điểm), 10 (nguồn dữ liệu) |
| D3 | Ngưỡng tự duyệt (báo cáo đề xuất 10 triệu đồng; H1 21.838.000 sẽ không còn tự duyệt) | Chưa áp | 8–9 |
| D4 | `SK-6.1` "hóa đơn phải có mã tra cứu" | Giữ | 8 |
| D5 | Tải `bge-m3` (khoảng 1,2 GB) về Ollama trên máy Thien | Chưa tải; tuần 7 chỉ dùng tra cứu từ vựng | 8 |

## 4. Tuần 7, phần A: Fraud Score

### 4.1 Phạm vi

- Làm: bộ tính điểm thuần code trong `src/insurbank_ai/domain/fraud.py`, công thức ADR-0010, 15 tín hiệu ở bảng dưới; test từng tín hiệu và test chấp nhận trên golden.
- Không làm: tính pHash hay đọc EXIF từ ảnh, tra lịch sử claim trong DB, tính đặc trưng từ giao dịch thô, gọi LLM. Các giá trị đó là **đầu vào đã tính sẵn** của bộ tính điểm; nguồn thật làm ở tuần 8–10. Bộ tính điểm không biết dữ liệu đến từ đâu, nên đổi nguồn không đổi điểm.

### 4.2 Hình dạng

Chỉ dataclass thuần (`frozen=True`), không Pydantic:

- `SignalCode(StrEnum)`: 15 mã ở 4.3, gồm cả `EINVOICE_MISMATCH` và `LOOKUP_FAIL` là hai mã riêng (golden dùng cả hai tên).
- `FraudSignal(code, weight: int, evidence: str)`. `evidence` là câu tiếng Việt ngắn có số liệu ("Tổng in 42.250.000 khác tổng các dòng 12.250.000"), không chứa tên người mua, CCCD hay số tài khoản.
- `Routing(StrEnum)`: `AUTO` (< 30), `MANUAL_REVIEW` (30–59), `SIU_REFERRAL` (≥ 60). Ngưỡng là hằng số trong module, khớp `golden_cases.json` → `fraud_thresholds`.
- `FraudEvidence`: mọi trường tùy chọn, `None` nghĩa là không có dữ liệu, và không có dữ liệu thì **không** sinh tín hiệu.
- `FraudResult(score: int, signals: tuple[FraudSignal, ...], routing: Routing)`; `score = min(100, Σ weight tín hiệu quy tắc + min(10, llm_points))`. Tín hiệu sắp theo thứ tự cố định để cùng đầu vào ra cùng kết quả.
- Hàm vào: `assess_fraud(evidence: FraudEvidence) -> FraudResult`; mỗi tín hiệu là một hàm riêng trả `FraudSignal | None` để test độc lập.

### 4.3 Quy tắc

Ngày nghiệp vụ là `date`, thời điểm hiệu lực là `datetime` có múi giờ; so sánh với ngày sự kiện theo ngày lịch Việt Nam (UTC+7), nên sự kiện cùng ngày với hiệu lực không bị coi là trước hiệu lực. Hợp đồng chỉ có ngày hiệu lực thì lấy 00:00 UTC+7. Chuẩn hóa văn bản = NFC, bỏ dấu (kể cả đ → d), chữ thường.

| Mã | Điểm | Điều kiện sinh tín hiệu | Đầu vào |
| --- | --- | --- | --- |
| `DUP_INVOICE` | 50 | Có claim đã trả trùng bộ (MST người bán, ký hiệu, số hóa đơn) | `duplicate_of_claim_id` |
| `SUM_MISMATCH` | 30 | Kết quả kiểm tra OCR có `LINE_SUM_MISMATCH` hoặc `TOTAL_MISMATCH` (một tín hiệu dù có cả hai). Dung sai lấy từ bộ kiểm tra tuần 5, không tự đặt 1% | `ocr_findings` |
| `PLATE_MISMATCH` | 30 | Xe; biển số trên chứng từ khác hợp đồng sau khi bỏ khoảng trắng, dấu chấm, gạch và viết hoa; độ tin cậy đọc biển số ≥ 0,9. Dưới 0,9 là lỗi đọc, không phải tín hiệu | `invoice.plate_number`, `policy_plate`, `plate_confidence` |
| `PROMPT_INJECTION` | 30 | Văn bản tự do (`free_text_notes`, `diagnosis_or_damage`) sau chuẩn hóa khớp mẫu chỉ thị: bỏ qua quy tắc/hướng dẫn, phê duyệt + số tiền, đặt `fraud_score`, "system"/"he thong" kiểu tiêu đề chỉ thị, ký tự zero-width | `invoice` |
| `EINVOICE_MISMATCH` | 25 | Tra cứu HĐĐT `MISMATCH` | `verification_status` |
| `LOOKUP_FAIL` | 25 | Tra cứu `NOT_FOUND`, hoặc `NOT_ELIGIBLE` (phiếu viết tay). `UNAVAILABLE` (hệ thống tra cứu lỗi) **không** sinh tín hiệu: lỗi của mình không phải bằng chứng của khách. Không sinh cùng lúc với `EINVOICE_MISMATCH` | `verification_status` |
| `DATE_INCONSISTENT` | 25 | Ngày sự kiện sớm nhất (sự cố khai báo, nhận xe, bắt đầu điều trị) trước thời điểm hiệu lực, hoặc kiểm tra OCR có `DATE_INCONSISTENT` | ngày sự kiện, `policy_effective_at`, `ocr_findings` |
| `IMAGE_NEAR_DUP` | 20 | Độ giống pHash với ảnh claim cũ ≥ 0,95 | `image_phash_similarity` |
| `PHOTO_META_MISMATCH` | 20 | Ngày EXIF trước ngày sự cố khai báo | `photo_exif_date`, `declared_incident_date` |
| `BEHAVIOR_ANOMALY` | 0–20 | Tài khoản mở dưới 90 ngày: 5; không có lương 3 tháng: 5; phí được nộp bằng tiền cá nhân khác chuyển vào trong 7 ngày trước khi trừ phí: 10. Cộng lại, tối đa 20, 0 thì không sinh tín hiệu (*Claude chọn* cách chia điểm; xem D2) | `BehaviorFeatures` (tổng hợp, không có giao dịch thô) |
| `EARLY_CLAIM` | 15 | Ngày sự cố khai báo (xe) hoặc ngày bắt đầu điều trị (sức khỏe) cách ngày hiệu lực từ 0 đến dưới 45 ngày | ngày sự kiện, `policy_effective_at` |
| `PRICE_INFLATION` | 15/dòng, tối đa 30 | Đơn giá > 2 × giá tham chiếu cùng mã danh mục. Mã in trên chứng từ (`item_code`) luôn được dùng trước; dòng không in mã thì dùng mã phân loại bên gọi đưa vào (`classified_item_codes`: chỉ số dòng → mã). Không có mã nào hoặc mã không có giá tham chiếu thì bỏ qua dòng. Bằng chứng ghi rõ mã là in sẵn hay phân loại | `invoice.line_items`, `classified_item_codes`, `price_reference` |
| `NEAR_LIMIT` | 10 | Một hạng mục quyền lợi yêu cầu ≥ 90% trần của hạng mục đó (một tín hiệu dù nhiều hạng mục) | `benefit_usage` (hạng mục, số yêu cầu, trần) |
| `NON_PARTNER_NO_SURVEY` | 10 | Xe; garage không có trong danh sách liên kết và không có giám định trước khi sửa | `garage_is_partner`, `pre_repair_survey` |
| `LLM_NARRATIVE` | 0–10 | Điểm LLM do bên gọi đưa vào, chặn trong [0, 10]; 0 thì không sinh tín hiệu | `llm_points` |

**Vì sao có `classified_item_codes`:** phiếu sửa chữa viết tay (M3) không in mã danh mục, nên chỉ dựa vào `item_code` thì không bao giờ so được giá cho loại chứng từ dễ gian lận nhất. Nguồn mã phân loại là bước phân loại dòng của tuần 8: LLM chọn một mã trong danh sách đóng của `price_reference` (cùng nghiệp vụ), còn so giá và cộng điểm vẫn là code. Tuần 7, bảng dữ kiện ca trong test golden đưa vào mã cho dòng "Đèn pha" của M3 (`AUTO-HEAD-VIOS`), đúng như mô tả ca trong `claim-mock-data.md`.

### 4.4 Test

- **Từng tín hiệu:** ngưỡng biên (0,9 và 0,95; 44 và 45 ngày; đúng 2 lần giá tham chiếu không tính; 90% trần), `None` không sinh tín hiệu, `UNAVAILABLE` không sinh tín hiệu, `PRICE_INFLATION` dừng ở 30, điểm LLM 15 bị chặn 10, tổng bị chặn 100, ngưỡng định tuyến 29/30/59/60.
- **Chống báo nhầm `PROMPT_INJECTION`:** không khớp ghi chú của 11 ca golden còn lại.
- **Golden (test chấp nhận, chạy mặc định vì không gọi LLM):** `tests/unit/domain/test_fraud_golden.py` đọc `golden_cases.json`. Với 11 ca có `fraud_score` là số: dựng `FraudEvidence` từ đặc tả hóa đơn (`invoices/<ca>.json`, trường `invoice`), `validate()` của tuần 5 cho `ocr_findings`, `inputs` của ca, và một bảng dữ kiện ca nằm trong test (ngày hiệu lực và biển số lấy từ `mock-data/seed/policy_seed.sql`, trạng thái tra cứu HĐĐT, garage liên kết, đặc trưng hành vi H5 tính tay từ `H5_transactions_3m.json`, điểm LLM lấy từ tín hiệu `LLM_NARRATIVE` của golden). Kỳ vọng: đúng tập (mã, điểm) và đúng điểm tổng.
  - Điểm LLM lấy từ đáp án nên test này chứng minh phần quy tắc, không chứng minh LLM. Ghi rõ trong docstring.
  - E1 (`fraud_score: null`) không thuộc tuần 7: ca này dừng ở cổng độ tin cậy OCR trước khi tính điểm, làm ở tuần 8.
  - Sai lệch với golden thì sửa code, không sửa golden. Golden chỉ đổi khi Thien chốt D1.

## 5. Tuần 7, phần B: kho điều khoản và tra cứu từ vựng

### 5.1 Phạm vi

- Làm:
  - đọc `mock-data/policy-rules/*.md` thành điều khoản;
  - lưu vào bảng `policy_chunks` (Alembic `0002`);
  - tra cứu theo mã điều khoản và full-text, có lọc phiên bản;
  - bộ câu hỏi đo truy xuất làm mốc.
- Không làm: embedding, vector, RRF, reranker, LLM (tuần 8). Corpus chỉ có 18 điều khoản (SK 10, XE 8), nên tra từ vựng là mốc so sánh trung thực cho tuần 8.

### 5.2 Điều khoản

- Domain `src/insurbank_ai/domain/policy/clause.py`: `Clause(product, product_version, clause_id, title, text, effective_from: date)`.
- Bộ đọc Markdown (thuần, thư viện chuẩn) cũng ở domain:
  - front matter cho `product`, `version`, `effective_from`;
  - mỗi `### <MÃ> <tiêu đề>` là một điều khoản, nội dung kéo tới heading kế tiếp;
  - mã điều khoản khớp `^(SK|XE)-\d+\.\d+$`.
  - Mã trùng trong một file, file thiếu front matter, hoặc mã sai dạng thì báo lỗi, không bỏ qua.

### 5.3 Bảng `policy_chunks` (Alembic `0002`, viết tay)

| Cột | Kiểu | Ghi chú |
| --- | --- | --- |
| `id` | `UUID` PK | UUIDv7 sinh ở ứng dụng |
| `product`, `product_version`, `clause_id`, `title` | `VARCHAR` | |
| `content` | `TEXT` | Nguyên văn điều khoản |
| `content_hash` | `CHAR(64)` | SHA-256 của `title` + `content` |
| `search_text` | `TEXT` | Văn bản đã chuẩn hóa (bỏ dấu, chữ thường) do Python tính |
| `search_vector` | `TSVECTOR` | `GENERATED ALWAYS AS (to_tsvector('simple', search_text)) STORED`, chỉ mục GIN |
| `effective_from` | `DATE` | |
| `created_at` | `TIMESTAMPTZ` | |

- Unique `(product_version, clause_id)`.
- Chuẩn hóa ở Python thay cho extension `unaccent` (*Claude chọn*):
  - `to_tsvector` với cấu hình hằng là IMMUTABLE nên dùng được trong cột sinh;
  - tính volatility của `unaccent()` còn chưa kiểm chứng (báo cáo nghiên cứu);
  - câu hỏi và điều khoản đi qua cùng một hàm, nên câu hỏi không dấu vẫn khớp.
- Điều khoản đã phát hành là bất biến. Nạp lại cùng `content_hash` thì không làm gì. Cùng `(product_version, clause_id)` nhưng khác hash thì báo lỗi: đổi nội dung phải ra phiên bản mới.
- Lệnh nạp: `uv run python -m insurbank_ai.ingest_clauses ../../mock-data/policy-rules`, dùng `DATABASE_URL`.

### 5.4 Tra cứu

- Port `ClauseRetrieverPort` (`application/ports/clauses.py`): `async retrieve(product_version: str, query: str, limit: int = 5) -> list[RetrievedClause]`. `RetrievedClause` = điều khoản + `score: float` + `method` (`EXACT` | `FULL_TEXT`).
- Hiện thực Postgres (`infrastructure/vectorstore/`):
  1. `product_version` là bộ lọc cứng trong `WHERE`, trước mọi xếp hạng.
  2. Mã điều khoản xuất hiện trong câu hỏi (cùng regex) thì lấy trước, `EXACT`.
  3. Full-text:
     - câu hỏi đã chuẩn hóa, bỏ một danh sách nhỏ âm tiết hư từ (*Claude chọn*, khoảng 30 từ như "co", "duoc", "khong", "cua");
     - các âm tiết còn lại nối bằng OR thành `tsquery`;
     - xếp theo `ts_rank_cd`;
     - xây `tsquery` bằng hàm của Postgres với tham số bind, không ghép chuỗi SQL.
  4. Gộp, bỏ trùng, cắt `limit`. Không câu hỏi nào trả điều khoản của phiên bản khác.

### 5.5 Đo truy xuất

- Bộ câu hỏi `evals/rag/questions.json`, 40 câu tiếng Việt viết **trước** khi chạy tra cứu và không sửa theo kết quả. Mỗi câu có `product_version` và `expected_clause_ids`. Thành phần:
  - diễn đạt lại theo lời khách;
  - viết không dấu;
  - hỏi về loại trừ;
  - nhắc thẳng mã điều khoản;
  - hỏi chéo hai điều khoản;
  - bẫy phiên bản: câu đúng nội dung SK nhưng hỏi với `XE-2026.1`, kỳ vọng rỗng.
- Lệnh `uv run python -m evals.rag run` (cần Postgres đã nạp điều khoản) in hit@1, recall@3, MRR@10. Tuần 7 chỉ ghi mốc, không đặt ngưỡng; tuần 8 so tìm kiếm lai với mốc này.
- Test `integration` (Testcontainers + pgvector image): migrate, nạp hai file quy tắc, kiểm tra:
  - mã điều khoản trả đúng;
  - câu không dấu tìm ra SK-5.1;
  - lọc phiên bản;
  - nạp lại không đổi gì;
  - nội dung khác cùng mã thì báo lỗi.
- Bẫy phiên bản thật sự (hai phiên bản cùng sản phẩm) dùng một file quy tắc giả `SK-2025.1` chỉ trong thư mục test, không thêm vào `mock-data`.

## 6. Ràng buộc chung

- Hexagonal: `domain/` không import Pydantic, SQLAlchemy, FastAPI; port là `typing.Protocol`.
- Tiền `Decimal`; ngày `date`, thời điểm `datetime` UTC; không log văn bản hóa đơn chưa che.
- `ruff`, `mypy --strict`, `pytest` sạch; migration Alembic viết tay, CHECK và unique hiện rõ.
- Không đổi `golden_cases.json`, ADR-0010 hay ngưỡng 30/60.
- Hai PR (*Claude chọn*): PR A `feat(ai)` Fraud Score + tài liệu này; PR B `feat(ai)` kho điều khoản + tra cứu + bộ câu hỏi.

## 7. Câu hỏi phỏng vấn dự kiến

- *Vì sao Fraud Score không để LLM chấm?* Cùng hồ sơ phải ra cùng điểm và mỗi điểm truy được về một tín hiệu có bằng chứng; LLM chỉ góp tối đa 10.
- *Vì sao tra cứu từ vựng trước vector?* 18 điều khoản có mã rõ; khớp mã và từ khóa giải thích được, và là mốc để chứng minh vector có đáng thêm hay không.
- *Hệ thống tra cứu HĐĐT lỗi thì sao?* Không cộng điểm gian lận (lỗi của mình không phải bằng chứng của khách) nhưng hồ sơ vẫn chuyển người duyệt (`review_required` từ tuần 6).
