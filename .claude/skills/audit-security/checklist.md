# Checklist rà soát bảo mật InsurBank

Mỗi mục: điều cần kiểm tra → dấu hiệu lỗi điển hình. Tham chiếu: OWASP API Security Top 10 (2023), OWASP ASVS, ADR trong `docs/adr/`.

## A. An toàn tiền tệ (riêng cho nghiệp vụ ngân hàng)

- [ ] **A1 Idempotency HTTP** (ADR-0006): mọi endpoint thay đổi tiền đọc `Idempotency-Key`; khóa lưu cùng `client_id` lấy từ JWT; `request_hash` so khớp; xử lý đủ 5 trường hợp (mới, khác hash → 422, COMPLETED → replay, IN_PROGRESS còn lease → 409, hết lease → tiếp quản có điều kiện). Lỗi: key chỉ lưu trong Redis/bộ nhớ, `client_id` lấy từ header.
- [ ] **A2 Chốt DB**: partial unique index `uq_payment_active_per_installment` còn nguyên; code bắt vi phạm theo tên constraint thay vì nuốt mọi `DataIntegrityViolationException`.
- [ ] **A3 Transaction**: không có lời gọi ngân hàng/HTTP/Kafka trong `@Transactional`; không dùng self-invocation tưởng là có transaction; TX2 ghi trạng thái + outbox + idempotency trong một commit.
- [ ] **A4 Không retry lệnh trừ tiền**: Resilience4j/Spring Retry không bọc `debit`; timeout → `UNKNOWN`.
- [ ] **A5 Race condition**: chuyển trạng thái có `@Version` hoặc UPDATE có điều kiện `WHERE status = ...`; số dư dùng `FOR UPDATE` hoặc `balance >= :amt`; trừ hạn mức bồi thường có khóa theo `policyId`. Lỗi: read-modify-write không khóa.
- [ ] **A6 Kiểu tiền**: `BigDecimal` (không `double/float`), so sánh `compareTo`, `setScale(2, RoundingMode.HALF_EVEN)` có chủ đích; `new BigDecimal(String)`; Avro `decimal(19,2)`; SQL `NUMERIC(19,2)`. Kiểm tra số tiền > 0 và currency hợp lệ ở biên.
- [ ] **A7 Số tiền từ đâu**: số tiền trừ lấy từ dữ liệu phía server (kỳ phí), không tin số tiền client gửi; `approvedAmount` bồi thường = min(AI đề xuất, hạn mức còn lại) do Java tính.
- [ ] **A8 Consumer Kafka**: inbox `processed_event` cùng transaction; commit offset thủ công sau khi xử lý; message lỗi vĩnh viễn đi DLT thay vì lặp vô hạn hoặc bị bỏ qua im lặng.

## B. Xác thực và phân quyền (API1, API2, API5)

- [ ] **B1** Mọi endpoint (trừ `/actuator/health/**`) yêu cầu JWT; service downstream tự kiểm tra lại token (zero trust), không tin rằng "đã qua Gateway".
- [ ] **B2 BOLA**: truy cập theo `policyId`/`paymentId`/`customerRef` có kiểm tra tài nguyên thuộc về chủ thể trong token (hoặc scope nội bộ). Lỗi: `GET /payments/{id}` trả mọi payment.
- [ ] **B3** Phân quyền theo scope/role cho thao tác nhạy cảm (duyệt bồi thường, đối soát tay, API nội bộ).
- [ ] **B4** JWT: kiểm tra `iss`, `aud`, `exp`; không tắt xác thực chữ ký; không log token.

## C. Dữ liệu nhạy cảm và PII (API3, Nghị định 13/2023/NĐ-CP)

- [ ] **C1** Không lưu PII thô (G7): chỉ `customer_ref`, `debit_account_ref`. Không log số tài khoản, CCCD, token, nội dung hóa đơn chưa che.
- [ ] **C2** Response không trả thừa field (entity JPA trả thẳng ra API là lỗi); DTO riêng.
- [ ] **C3** `ProblemDetail` không chứa stack trace, SQL, tên bảng, message exception gốc.
- [ ] **C4** AI: dữ liệu gửi LLM đi qua `pii/masking`; chỉ dữ liệu `mock-data/` lên Gemini free tier; cross-sell chỉ nhận bản tổng hợp theo nhóm, không giao dịch thô.

## D. Injection và đầu vào không tin cậy (API8, API10)

- [ ] **D1 SQL**: native query dùng tham số bind, không nối chuỗi; `ORDER BY`/tên cột động lấy từ whitelist.
- [ ] **D2 Bean Validation / Pydantic** ở biên: độ dài chuỗi, định dạng UUID, giới hạn số tiền, enum hợp lệ.
- [ ] **D3 Prompt injection**: văn bản hóa đơn bọc trong `<untrusted_invoice_data>`; output LLM được kiểm tra cứng bằng code; LLM không có tool thực thi hành động tiền.
- [ ] **D4 Deserialization**: Kafka dùng `KafkaAvroDeserializer` + `specific.avro.reader`; không `JsonDeserializer` với trusted packages `*`; không Java serialization.
- [ ] **D5 Upload ảnh** (AI): giới hạn kích thước, kiểm tra MIME bằng nội dung, không ghi theo tên file client gửi.

## E. Giới hạn tài nguyên (API4, API6)

- [ ] **E1** Rate limit tại Gateway cho route thanh toán; timeout cho mọi client HTTP; giới hạn kích thước body; phân trang có `max size`.
- [ ] **E2** Job quét theo lô có `LIMIT`; không tải toàn bảng vào bộ nhớ.

## F. Cấu hình và hạ tầng (API7, API9)

- [ ] **F1** Secret không nằm trong code, `application*.yml` (trừ giá trị local giả trong profile `local`), Dockerfile, workflow. Đọc từ biến môi trường / secret manager.
- [ ] **F2** Actuator chỉ mở `health`, `info`, `prometheus`; không `env`, `heapdump`, `beans` ra ngoài.
- [ ] **F3** CORS không `*` kèm credentials; Spring Security không `permitAll()` rộng.
- [ ] **F4** Dockerfile chạy user không phải root, image base có tag cố định, không copy `.env`.
- [ ] **F5** GitHub Actions: `permissions` tối thiểu, action có version, không in secret.
- [ ] **F6** Dependency: phiên bản có CVE nghiêm trọng đã biết (Spring, Jackson, Netty, Kafka client, LangChain, FastAPI). Ghi "Cần xác minh" và đề xuất chạy OWASP Dependency-Check / `pip-audit` nếu không chắc.

## G. Kiểm toán và quan sát

- [ ] **G1** Mỗi thay đổi trạng thái tiền có lịch sử (`payment_status_history`, `policy_status_history`) với thời điểm và lý do.
- [ ] **G2** Log có `correlation_id`; quyết định bồi thường lưu prompt version, model, tín hiệu Fraud Score để giải trình.
- [ ] **G3** Metric/cảnh báo cho payment `UNKNOWN` tồn đọng và outbox kẹt.
