# Architecture Decision Records

Mỗi quyết định kiến trúc có ảnh hưởng lâu dài được ghi thành một ADR ngắn theo mẫu [0000-template.md](0000-template.md). ADR đã `Accepted` thì không sửa nội dung; muốn đổi thì viết ADR mới với trạng thái `Supersedes ADR-xxxx`.

| ADR | Tiêu đề | Trạng thái | Ngày |
| --- | --- | --- | --- |
| [0001](0001-monorepo-polyglot-microservices.md) | Monorepo cho polyglot microservices | Accepted | 2026-12-01 |
| [0002](0002-maven-build.md) | Maven làm build tool cho Java | Accepted | 2026-12-01 |
| [0003](0003-split-payment-policy-database-per-service.md) | Tách Payment và Policy, mỗi service một database | Accepted | 2026-12-01 |
| [0004](0004-avro-schema-registry.md) | Avro + Confluent Schema Registry cho sự kiện | Accepted | 2026-12-01 |
| [0005](0005-transactional-outbox-inbox.md) | Transactional Outbox + Inbox | Accepted | 2026-12-01 |
| [0006](0006-idempotency-and-locking.md) | Idempotency-Key, partial unique index và Redis lock | Accepted | 2026-12-01 |
| [0007](0007-auto-debit-two-short-transactions.md) | Auto-debit bằng hai transaction ngắn | Accepted | 2026-12-01 |
| [0008](0008-data-conventions.md) | Quy ước dữ liệu PostgreSQL (G1 đến G7) | Accepted | 2026-12-01 |
| [0009](0009-vision-llm-gemini-ollama.md) | Vision LLM: Gemini Flash, dự phòng Ollama + Qwen2.5-VL | Accepted | 2026-12-01 |
| [0010](0010-deterministic-fraud-score.md) | Fraud Score deterministic, LLM chỉ góp tối đa 10 điểm | Accepted | 2026-12-01 |
| [0011](0011-kafka-error-handling-and-relay.md) | Inbox trong TX1, retry/DLT cho consumer, phân loại lỗi của OutboxRelay | Accepted | 2026-12-01 |
| [0012](0012-payment-reconciliation.md) | Đối soát payment treo bằng tra cứu ngân hàng, lệnh trích nợ có hạn hiệu lực | Accepted | 2026-12-01 |
| [0013](0013-manual-api-recollects-failed-installments.md) | MANUAL_API chỉ thu lại kỳ phí đã thất bại, dữ liệu kỳ lấy từ lần thu trước | Accepted | 2026-12-04 |
