# Đánh giá tra cứu điều khoản tuần 8: từ vựng, vector bge-m3 và tìm kiếm lai RRF (16/12/2026)

> 40 câu hỏi (35 có đáp án) trên 18 điều khoản giả lập: một câu đổi kết quả là 0,029 điểm hit@1. Báo cáo này dùng để chọn cấu hình và tìm kiểu lỗi, không phải số liệu để tuyên bố độ chính xác.

Theo [thiết kế tuần 8](../plans/2026-12-15-claim-assessment-week8-design.md), mục 13. Bộ câu hỏi `services/ai-intelligent-service/evals/rag/questions.json` viết ở tuần 7, trước khi có tra cứu, và không sửa theo kết quả.

## Chạy lại

```bash
cd services/ai-intelligent-service
uv run alembic upgrade head
uv run python -m insurbank_ai.ingest_clauses ../../mock-data/policy-rules
uv run python -m insurbank_ai.embed_clauses          # cần Ollama có bge-m3
uv run python -m evals.rag run --retriever lexical   # hoặc vector | hybrid
```

## Điều kiện đo

- PostgreSQL 16 + pgvector (`pgvector/pgvector:pg16`), DB trống, migrate tới `0004`, nạp 18 điều khoản (`SK-2026.1`: 10, `XE-2026.1`: 8).
- Embedding: `bge-m3` trên Ollama local, digest `7907646426070047a77226ac3e684fbbe8410524f7b4a74d02837e43f2146bab`, 1024 chiều, 100% CPU. Văn bản điều khoản là `tiêu đề + "\n" + nội dung`; câu hỏi giữ nguyên văn.
- Tìm kiếm lai: mã điều khoản khớp nguyên văn đứng đầu; phần còn lại trộn RRF với k = 60, mỗi bên tối đa 20 ứng viên. k và số ứng viên chọn trước khi đo.
- Không gửi gì ra ngoài máy.

## Kết quả

| Bộ tra cứu | hit@1 | recall@3 | MRR@10 |
| --- | --- | --- | --- |
| `lexical` (mốc tuần 7) | 0,629 | 0,805 | 0,740 |
| `vector` (chỉ bge-m3) | 0,771 | **0,871** | 0,828 |
| `hybrid` (RRF) | **0,771** | 0,862 | **0,852** |

Theo nhóm câu hỏi, hit@1:

| Nhóm | n | `lexical` | `vector` | `hybrid` |
| --- | --- | --- | --- | --- |
| paraphrase (diễn đạt khác văn bản) | 12 | 0,417 | **1,000** | 0,750 |
| unaccented (gõ không dấu) | 7 | **0,714** | 0,286 | 0,429 |
| exclusion (hỏi loại trừ) | 7 | 0,429 | **0,857** | **0,857** |
| explicit_code (nêu mã điều khoản) | 4 | **1,000** | 0,500 | **1,000** |
| cross_clause (cần nhiều điều khoản) | 5 | **1,000** | **1,000** | **1,000** |

Bẫy phiên bản (hỏi điều khoản sức khỏe trên phiên bản xe, kỳ vọng rỗng): cả ba bộ đều trả "điều khoản gần nhất" của phiên bản xe ở 5/5 câu; không bộ nào trả điều khoản của phiên bản khác, vì `product_version` là bộ lọc cứng trong `WHERE`.

## Đọc kết quả

- **Hai nhánh bù nhau.** Vector hiểu câu diễn đạt khác văn bản ("bệnh tôi mắc từ trước khi mua hợp đồng" → SK-3.1 thời gian chờ) mà từ vựng bỏ lỡ. Từ vựng mạnh ở mã điều khoản và câu không dấu. Tìm kiếm lai giữ được cả hai: không thua mốc ở nhóm nào trừ câu không dấu.
- **Câu không dấu là điểm yếu của bge-m3**: "phau thuat cat mi lam dep" hay "di dieu tri o nuoc ngoai" không gần vector của văn bản có dấu. Tìm kiếm lai kéo lại một phần (0,286 → 0,429) nhưng vẫn dưới mốc từ vựng (0,714), vì RRF cho hai danh sách trọng số ngang nhau.
- **Mã điều khoản**: vector đơn thuần chỉ đúng 2/4 ("Điều SK-4.2 quy định gì?" ra SK-4.1). Tìm kiếm lai đúng 4/4 nhờ đặt mã khớp nguyên văn lên đầu, không qua RRF.
- **RRF làm loãng một số câu vector đúng**: 3 câu paraphrase (Q02, Q05, Q12) vector đúng ở hạng 1 nhưng tìm kiếm lai xếp hạng 2, vì từ vựng xếp điều khoản khác lên đầu. Đổi trọng số theo kết quả này sẽ là tinh chỉnh trên chính bộ đo, nên không làm.
- **Bẫy phiên bản không giải được bằng xếp hạng**: trả rỗng cần một ngưỡng độ liên quan, mà ngưỡng chọn trên 5 câu là khớp quá mức. Ở thẩm định, điều này không gây hại tiền: LLM chỉ được trích điều khoản trong danh sách đóng, và code kiểm lại số tiền.

## Tác động lên thẩm định

Chạy 12 ca golden qua `AssessClaim` với bộ tra cứu lai thật (bge-m3, cùng DB) và LLM giả trả đáp án: **12/12 giữ nguyên quyết định, số tiền duyệt và điều khoản trích dẫn**. Ngữ cảnh gửi LLM có 6-10 điều khoản mỗi ca (danh sách loại trừ luôn đủ, cộng điều khoản tra được). Tra cứu chỉ thêm ngữ cảnh, không thay quyết định tiền.

## Độ trễ và khởi động nguội

| Lần gọi `/api/embed` (một câu hỏi, CPU) | Thời gian |
| --- | --- |
| Đầu tiên, model chưa nạp | 3,4 s |
| Tiếp theo | 0,4 s |

- `OLLAMA_EMBED_TIMEOUT_SECONDS` mặc định 5 giây: đủ cho lần nạp nguội của một câu hỏi. Hết giờ thì câu hỏi đó chỉ tra bằng từ vựng (log cảnh báo).
- Tính vector theo lô (CLI `embed_clauses`, bộ đo) dùng trần 120 giây: lần chạy đầu với trần 5 giây đã hết giờ ở lô 16 điều khoản. Bộ đo gọi khởi động model trước và dừng hẳn nếu lỗi, để `hybrid` không âm thầm in số của `lexical`.

## Quyết định

- Tìm kiếm lai hơn mốc tuần 7 ở cả ba chỉ số và không đổi kết quả golden, nên **khuyến nghị bật `CLAUSE_RETRIEVAL=hybrid`** ở môi trường local (`.env.example`).
- **Mặc định trong code vẫn là `lexical`**: chạy không cần Ollama hay bước tính vector, nên test và CI không phụ thuộc model. Bật `hybrid` mà thiếu vector thì service vẫn chạy, cảnh báo lúc khởi động.
- Việc còn mở: cải thiện câu không dấu (VD thêm bản bỏ dấu của điều khoản vào văn bản embedding) cần bộ câu hỏi mới để đo, không đo lại trên bộ này.
