# ADR-0009: Vision LLM là Gemini Flash, dự phòng Ollama + Qwen2.5-VL

- **Trạng thái:** Accepted
- **Ngày:** 2026-12-01
- **Người quyết định:** Thien

## Bối cảnh

Module OCR cần một Vision LLM đọc ảnh hóa đơn tiếng Việt và trả JSON theo schema. Yêu cầu: **miễn phí**.

## Quyết định

- **Chính:** Gemini Flash qua Gemini API free tier (`langchain-google-genai`), dùng structured output theo `InvoiceExtraction` (Pydantic).
- **Dự phòng:** Ollama + Qwen2.5-VL chạy local (`langchain-ollama`). `infrastructure/llm/fallback.py` tự chuyển khi Gemini trả 429 hoặc hết quota.
- **Test/CI:** `FakeVisionExtractor` trả kết quả cố định, không tốn token.
- Cả ba nằm sau port `VisionExtractorPort` (`typing.Protocol`), chọn bằng biến môi trường `VISION_PROVIDER`.
- **Chỉ gửi dữ liệu giả lập** trong `mock-data/` lên gói miễn phí, luôn đi qua `pii/masking.py` trước.

## Hệ quả

- Tích cực: chi phí 0; đổi nhà cung cấp chỉ sửa một adapter.
- Tích cực: `tests/evals/` so sánh độ chính xác Gemini và Qwen trên cùng bộ 12 hóa đơn.
- Tiêu cực: free tier có giới hạn request và điều khoản cho phép dùng dữ liệu để cải thiện sản phẩm; không phù hợp dữ liệu thật. Giới hạn thay đổi theo thời gian, xem trang rate limits của Gemini API.
- Tiêu cực: Ollama + Qwen2.5-VL 7B cần khoảng 6 GB bộ nhớ.

## Câu trả lời phỏng vấn

> Model nằm sau một port nên đổi Gemini sang model nội bộ chỉ là đổi adapter. Ở ngân hàng thật, dữ liệu khách hàng không ra ngoài; vì vậy có sẵn phương án self-host bằng Ollama.
