# InsurBank Unified Gateway

Cổng thanh toán phí bảo hiểm và Trợ lý thẩm định bồi thường liên ngân hàng, mô phỏng nghiệp vụ **Bancassurance**: ngân hàng bán và thu phí bảo hiểm qua tài khoản thanh toán của khách, công ty bảo hiểm thẩm định bồi thường có hỗ trợ AI.

> Trạng thái: **khởi tạo repository (Tuần 0)**. Repo đã có tài liệu kiến trúc, ADR, migration Flyway, hợp đồng sự kiện Avro, OpenAPI khung, mock data và hạ tầng local. Code nghiệp vụ bắt đầu từ Tuần 1.

## Kiến trúc tổng quan

Polyglot microservices, Java và Python **không gộp chung một service**. Các service chỉ chia sẻ hợp đồng trong `contracts/`.

```mermaid
flowchart LR
    Client[Mobile / Internet Banking] --> GW[API Gateway<br/>Spring Cloud Gateway]
    GW --> POL[Policy Service<br/>Java 21 + Spring Boot 3]
    GW --> PAY[Payment Service<br/>Java 21 + Spring Boot 3]
    GW --> AI[AI Intelligent Service<br/>Python 3.12 + FastAPI]
    POL -- PremiumDue --> K[(Kafka + Schema Registry<br/>Avro)]
    K -- PremiumDue --> PAY
    PAY -- PaymentSucceeded / PaymentFailed --> K
    K -- PaymentSucceeded / PaymentFailed --> POL
    K -- PaymentSucceeded --> AI
    POL -- ClaimApproved --> K
    K -- ClaimApproved --> PAY
    PAY -- REST: OCR / Claim --> AI
    POL --- PDB[(policy_db)]
    PAY --- PADB[(payment_db<br/>+ mock_core_bank)]
    PAY --- R[(Redis lock)]
    AI --- VDB[(ai_db + pgvector)]
    AI -. Gemini Flash / Ollama Qwen2.5-VL .- LLM[Vision LLM]
```

| Thành phần | Công nghệ | Trách nhiệm |
| --- | --- | --- |
| `services/api-gateway` | Spring Cloud Gateway | Routing, xác thực JWT, rate limit, correlation id |
| `services/policy-service` | Java 21, Spring Boot 3, Maven | Hợp đồng, lịch kỳ phí, hạn mức bồi thường; phát `PremiumDue`, `ClaimApproved`; cập nhật trạng thái khi nhận kết quả thanh toán |
| `services/payment-service` | Java 21, Spring Boot 3, Maven | Auto-debit có Idempotency, Redis lock, Outbox + Kafka, lịch sử giao dịch 3 tháng |
| `services/ai-intelligent-service` | Python 3.12, FastAPI, LangChain, pgvector | OCR hóa đơn (Vision LLM), Claim RAG + Fraud Score, Cross-sell pitch |
| `contracts/` | Avro, OpenAPI 3.1 | Nguồn sự thật duy nhất cho giao tiếp giữa các service |
| `infra/` | Docker Compose, Kubernetes (Kustomize), Prometheus, Grafana | Hạ tầng local và triển khai |

Chi tiết: [docs/architecture.md](docs/architecture.md).

## Cấu trúc repository

```text
insurbank-unified-gateway/
├── services/
│   ├── api-gateway/               # Spring Cloud Gateway
│   ├── payment-service/           # Java: auto-debit, idempotency, outbox
│   ├── policy-service/            # Java: hợp đồng, kỳ phí
│   └── ai-intelligent-service/    # Python: OCR, Claim RAG, Cross-sell
├── contracts/
│   ├── events/                    # *.avsc: PremiumDue, PaymentSucceeded, PaymentFailed, ClaimApproved
│   └── openapi/                   # payment.yaml, policy.yaml, ai-service.yaml
├── infra/
│   ├── docker/                    # docker-compose.yml cho hạ tầng local
│   ├── k8s/                       # Kustomize base + overlays (Tuần 9-10)
│   └── observability/             # Prometheus, Grafana
├── mock-data/                     # quy tắc hợp đồng, bảng giá, 12 ca bồi thường, seed SQL
├── docs/
│   ├── architecture.md
│   ├── database-schema.md
│   ├── claim-mock-data.md
│   ├── adr/                       # Architecture Decision Records
│   └── diagrams/
└── .github/workflows/             # CI tách theo path
```

## Chạy hạ tầng local

Yêu cầu: Docker 24+, Java 21, Maven 3.9+, Python 3.12, [uv](https://docs.astral.sh/uv/).

```bash
cp .env.example .env                 # điền GEMINI_API_KEY nếu dùng Gemini
make infra-up                        # Postgres x3, Redis, Kafka (KRaft), Schema Registry, Kafka UI
make infra-up-llm                    # thêm Ollama (Vision LLM dự phòng, tải model ~6GB)
make infra-ps
make infra-down
```

| Dịch vụ | Cổng host | Ghi chú |
| --- | --- | --- |
| policy-db (PostgreSQL 16) | 5433 | DB `policy_db` |
| payment-db (PostgreSQL 16) | 5434 | DB `payment_db`, gồm schema `mock_core_bank` cho profile local |
| ai-db (PostgreSQL 16 + pgvector) | 5435 | DB `ai_db` |
| Redis 7 | 6379 | Distributed lock |
| Kafka (KRaft) | 9092 | Broker đơn cho dev |
| Schema Registry | 8081 | Avro, compatibility BACKWARD |
| Kafka UI | 8090 | Quan sát topic và message |
| Ollama | 11434 | Profile `llm` |

Build từng service:

```bash
make build-payment     # mvn -f services/payment-service verify
make build-policy
make build-gateway
make test-ai           # uv run pytest trong services/ai-intelligent-service
```

## Quyết định đã chốt

| Hạng mục | Quyết định | ADR |
| --- | --- | --- |
| Tổ chức repo | Monorepo, mỗi service build và deploy độc lập | [0001](docs/adr/0001-monorepo-polyglot-microservices.md) |
| Build Java | Maven, mỗi service một `pom.xml` | [0002](docs/adr/0002-maven-build.md) |
| Ranh giới service | Tách Payment và Policy, mỗi service một DB | [0003](docs/adr/0003-split-payment-policy-database-per-service.md) |
| Sự kiện | Avro + Confluent Schema Registry | [0004](docs/adr/0004-avro-schema-registry.md) |
| Phát sự kiện | Transactional Outbox + Inbox (`processed_event`) | [0005](docs/adr/0005-transactional-outbox-inbox.md) |
| Chống trừ tiền 2 lần | Idempotency-Key + partial unique index; Redis lock chỉ là lớp tối ưu | [0006](docs/adr/0006-idempotency-and-locking.md) |
| Luồng thu phí | Hai transaction ngắn kẹp lời gọi ngân hàng; timeout thành `UNKNOWN` | [0007](docs/adr/0007-auto-debit-two-short-transactions.md) |
| Quy ước dữ liệu | PostgreSQL 16, UUIDv7, `NUMERIC(19,2)`, `VARCHAR + CHECK`, không lưu PII thô | [0008](docs/adr/0008-data-conventions.md) |
| Vision LLM | Gemini Flash free tier, dự phòng Ollama + Qwen2.5-VL; chỉ gửi dữ liệu giả lập | [0009](docs/adr/0009-vision-llm-gemini-ollama.md) |
| Fraud Score | Quy tắc deterministic bằng code, LLM tối đa 10 điểm | [0010](docs/adr/0010-deterministic-fraud-score.md) |

## Lộ trình 12 tuần

| Giai đoạn | Tuần | Kết quả |
| --- | --- | --- |
| Java Core | 1-4 | Policy + Payment, PostgreSQL, Redis lock, Outbox + Kafka, unit/integration test (Testcontainers) |
| AI Service | 5-8 | OCR hóa đơn, Claim RAG + Fraud Score, Cross-sell, kết nối REST/Kafka với Java |
| DevOps + Portfolio | 9-12 | Docker multi-stage, Kubernetes, GitHub Actions, Prometheus/Grafana, README portfolio |

## Tài liệu

- [Kiến trúc](docs/architecture.md)
- [Database schema Payment & Policy](docs/database-schema.md)
- [Mock data luồng thẩm định bồi thường](docs/claim-mock-data.md)
- [ADR](docs/adr/)

## Lưu ý về dữ liệu

Toàn bộ dữ liệu trong `mock-data/` là **giả lập**: tên người, mã số thuế, số hợp đồng, biển số đều hư cấu. Không đưa dữ liệu khách hàng thật vào repo hay gửi lên LLM gói miễn phí (xem ADR 0009).
