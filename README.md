# InsurBank Unified Gateway

An insurance premium payment gateway and an AI-assisted claim assessment assistant that simulate the **Bancassurance** business: a bank sells insurance and collects premiums from the customer's current account, and the insurer assesses claims with AI support.

> **Status: Week 10 of 12.** Both sides of premium collection are implemented and talk only through Kafka events. An end-to-end suite runs the real jars of both services (two processes each) against Kafka, Schema Registry, PostgreSQL and Redis, covering a normal collection, a retry after insufficient funds, a lost bank response settled by reconciliation, and claim payouts approved over real HTTP with signed JWTs (including two concurrent claims against one limit and a lost credit response) ([tests/e2e](tests/e2e/README.md)). Payment Service handles auto-debit, the manual re-collection API, idempotency, Redis lock, reconciliation of stuck payments and retention jobs. Policy Service publishes due installments, applies payment results, schedules retries and runs the grace period and lapse rules. It also makes the final money decision on claims: it caps the AI-proposed amount by the remaining annual limit under a per-policy row lock and publishes `ClaimApproved` in the same transaction (a 50-thread test proves two concurrent claims never spend more than the limit). Payment Service consumes `ClaimApproved` and credits the customer's account exactly once per claim, with the same two-short-transactions pattern as auto-debit (a timeout leaves the payout `UNKNOWN`, never resent; the reconciliation job settles it by asking the bank). Both use a transactional outbox/inbox with Avro and are covered by unit tests, ArchUnit rules and Testcontainers integration tests. AI Service reads invoices asynchronously: `POST /v1/ocr/invoices` returns `202` with a job, a worker reads the image with Gemini (synthetic images only) or a local Qwen3-VL on Ollama, checks it deterministically in code and against a synthetic e-invoice registry, and the client polls `GET /v1/ocr/jobs/{jobId}` (JWT-owned jobs, RFC 9457 errors, money as decimal strings). An [OCR evaluation harness](services/ai-intelligent-service/evals/README.md) scores the extractors on synthetic invoices: the local Qwen3-VL 8b-instruct read all 300 calibration totals correctly with no false alarms and calibrated per-field confidence (ECE 0.01), but missed one target, with 4 empty subtotals not flagged ([results](services/ai-intelligent-service/README.md#measured-results-week-6)). Claims can now be submitted end to end through Policy Service (`POST /v1/claims` with an invoice image): a background job on every pod leases each submission with `FOR UPDATE SKIP LOCKED`, calls AI for OCR and assessment and Payment for aggregated account-behaviour features outside any transaction, then stores the AI report and auto-approves the payout in one transaction only when the fraud score is below 30 and the bank data was actually available; everything else waits for a reviewer, who can lower but never raise the amount ([Policy Service](services/policy-service/README.md#features)). API Gateway is scaffolded (architecture, contracts) and comes later.

## Architecture overview

Polyglot microservices: Java and Python are **never merged into one service**. Services share only the contracts in `contracts/`.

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
    POL -- REST: OCR / assess --> AI
    POL -- REST: behaviour features --> PAY
    POL --- PDB[(policy_db)]
    PAY --- PADB[(payment_db<br/>+ mock_core_bank)]
    PAY --- R[(Redis lock)]
    AI --- VDB[(ai_db + pgvector)]
    AI -. Gemini Flash / Ollama Qwen3-VL 8b-instruct .- LLM[Vision LLM]
```

| Component | Technology | Responsibility |
| --- | --- | --- |
| `services/api-gateway` | Spring Cloud Gateway | Routing, JWT validation, rate limiting, correlation id |
| `services/policy-service` | Java 21, Spring Boot 3, Maven | Policies, premium schedules, claim limits; claim submission pipeline (OCR → AI assessment → auto-approval or reviewer); publishes `PremiumDue` and `ClaimApproved`; updates status from payment results |
| `services/payment-service` | Java 21, Spring Boot 3, Maven | Auto-debit with idempotency, Redis lock, outbox + Kafka, reconciliation, 3-month transaction history |
| `services/ai-intelligent-service` | Python 3.12, FastAPI, httpx Vision adapters (Gemini primary, Qwen3-VL 8b-instruct on Ollama as fallback), SQLAlchemy + Alembic, pgvector | Async invoice OCR jobs (Vision LLM), Claim RAG (hybrid full-text + bge-m3 vector retrieval) + Fraud Score, cross-sell pitch |
| `contracts/` | Avro, OpenAPI 3.1 | Single source of truth for inter-service communication |
| `infra/` | Docker Compose, Kubernetes (Kustomize), Prometheus, Grafana | Local infrastructure and deployment |

Details: [docs/architecture.md](docs/architecture.md).

## Non-functional requirements

In priority order:

1. **Never charge twice** for the same installment, whether the client retries, Kafka redelivers or a pod crashes mid-call.
2. **Never lose an event** between the database and Kafka.
3. **AI is explainable and auditable**: AI only recommends; Java code decides every amount of money.

## Payment Service highlights

| Problem | Solution | ADR |
| --- | --- | --- |
| Double charge on retry or concurrency | Three layers: Redis lock per policy (fail-closed), `Idempotency-Key`, and a partial unique index allowing one active payment per installment. A 50-thread test proves exactly one debit | [0006](docs/adr/0006-idempotency-and-locking.md) |
| Calling the bank inside a DB transaction | Two short transactions around the bank call; a timeout becomes `UNKNOWN` and is never retried automatically | [0007](docs/adr/0007-auto-debit-two-short-transactions.md) |
| Lost or duplicated events | Transactional outbox with a relay, inbox (`processed_event`) on the consumer side, retry + DLT | [0005](docs/adr/0005-transactional-outbox-inbox.md), [0011](docs/adr/0011-kafka-error-handling-and-relay.md) |
| Payments stuck in `UNKNOWN` / `PROCESSING` | Reconciliation job that only inquires the bank and never re-debits; debit instructions expire after 2 minutes | [0012](docs/adr/0012-payment-reconciliation.md) |
| Manual collection without trusting client data | `POST /v1/payments` only re-collects a failed installment, using the account and amount of that failed payment | [0013](docs/adr/0013-manual-api-recollects-failed-installments.md) |

## Repository layout

```text
insurbank-unified-gateway/
├── services/
│   ├── api-gateway/               # Spring Cloud Gateway
│   ├── payment-service/           # Java: auto-debit, idempotency, outbox, reconciliation
│   ├── policy-service/            # Java: policies, premium schedules
│   └── ai-intelligent-service/    # Python: OCR, Claim RAG, cross-sell
├── contracts/
│   ├── events/                    # *.avsc: PremiumDue, PaymentSucceeded, PaymentFailed, ClaimApproved
│   └── openapi/                   # payment.yaml, policy.yaml, ai-service.yaml
├── infra/
│   ├── docker/                    # docker-compose.yml for local infrastructure
│   ├── k8s/                       # Kustomize base + overlays (weeks 9-10)
│   └── observability/             # Prometheus, Grafana
├── tests/
│   └── e2e/                       # end-to-end tests: real service jars + Testcontainers
├── mock-data/                     # policy rules, price list, 12 claim cases, seed SQL
├── docs/
│   ├── architecture.md
│   ├── database-schema.md
│   ├── claim-mock-data.md
│   ├── adr/                       # Architecture Decision Records
│   └── diagrams/
└── .github/workflows/             # CI split by path
```

## Running locally

Requirements: Docker 24+, Java 21, Maven 3.9+, Python 3.12, [uv](https://docs.astral.sh/uv/).

```bash
cp .env.example .env                 # set GEMINI_API_KEY if you use Gemini (Windows: copy .env.example .env)
make infra-up                        # PostgreSQL x3, Redis, Kafka (KRaft), Schema Registry, Kafka UI
make infra-up-llm                    # adds Ollama (fallback Vision LLM); then `ollama pull qwen3-vl:8b-instruct` (~6 GB)
make infra-ps
make infra-down
```

| Service | Host port | Notes |
| --- | --- | --- |
| policy-db (PostgreSQL 16) | 5433 | Database `policy_db` |
| payment-db (PostgreSQL 16) | 5434 | Database `payment_db`, including the `mock_core_bank` schema for the local profile |
| ai-db (PostgreSQL 16 + pgvector) | 5435 | Database `ai_db` |
| Redis 7 | 6379 | Distributed lock |
| Kafka (KRaft) | 9092 | Single broker for development |
| Schema Registry | 8085 | Avro, BACKWARD compatibility |
| Kafka UI | 8090 | Browse topics and messages |
| Ollama | 11434 | `llm` profile |

Build each service:

```bash
make build-payment     # mvn -f services/payment-service verify (needs Docker for Testcontainers)
make build-policy
make build-gateway
make test-ai           # uv run pytest in services/ai-intelligent-service
make e2e               # package Payment + Policy, then run tests/e2e (needs Docker, not infra-up)
```

On Windows without `make`, run the Maven commands listed in [tests/e2e/README.md](tests/e2e/README.md).

To run invoice OCR locally (Ollama, `uv run alembic upgrade head`, `VISION_PROVIDER=ollama`), see [services/ai-intelligent-service/README.md](services/ai-intelligent-service/README.md#run-ocr-locally).

## Key decisions

| Area | Decision | ADR |
| --- | --- | --- |
| Repository | Monorepo; each service is built and deployed independently | [0001](docs/adr/0001-monorepo-polyglot-microservices.md) |
| Java build | Maven, one `pom.xml` per service | [0002](docs/adr/0002-maven-build.md) |
| Service boundaries | Payment and Policy are separate services, each with its own database | [0003](docs/adr/0003-split-payment-policy-database-per-service.md) |
| Events | Avro + Confluent Schema Registry | [0004](docs/adr/0004-avro-schema-registry.md) |
| Publishing events | Transactional outbox + inbox (`processed_event`) | [0005](docs/adr/0005-transactional-outbox-inbox.md) |
| Preventing double charges | Idempotency-Key + partial unique index; the Redis lock is only an optimization layer | [0006](docs/adr/0006-idempotency-and-locking.md) |
| Collection flow | Two short transactions around the bank call; a timeout becomes `UNKNOWN` | [0007](docs/adr/0007-auto-debit-two-short-transactions.md) |
| Data conventions | PostgreSQL 16, UUIDv7, `NUMERIC(19,2)`, `VARCHAR + CHECK`, no raw PII | [0008](docs/adr/0008-data-conventions.md) |
| Vision LLM | Gemini Flash free tier with Ollama + Qwen2.5-VL as fallback; only mock data is sent (superseded by 0016) | [0009](docs/adr/0009-vision-llm-gemini-ollama.md) |
| Vision OCR | Gemini primary, Qwen3-VL on Ollama as fallback on availability only; only PNGs labelled `SYNTHETIC` reach Gemini; OCR runs as asynchronous jobs (`202` + poll) | [0016](docs/adr/0016-vision-ocr-fallback-and-async.md) |
| Fraud Score | Deterministic rules in code; the LLM contributes at most 10 points | [0010](docs/adr/0010-deterministic-fraud-score.md) |
| Kafka errors | Inbox in TX1, infinite retry + DLT for consumers, relay keeps events `NEW` on Kafka errors, Redis down means fail-closed | [0011](docs/adr/0011-kafka-error-handling-and-relay.md) |
| Reconciliation | Stuck payments are resolved by inquiring the bank; debit instructions expire | [0012](docs/adr/0012-payment-reconciliation.md) |
| Manual collection | `MANUAL_API` only re-collects failed installments with data from the previous attempt | [0013](docs/adr/0013-manual-api-recollects-failed-installments.md) |
| Retry, grace, lapse | Failed installments are retried daily within the grace period; the policy lapses once its oldest unpaid installment is past grace | [0014](docs/adr/0014-premium-retry-grace-and-lapse.md) |
| OCR evaluation | Invoice OCR is scored on synthetic invoices whose ground truth is known by construction; scores may be higher than on real photos | [0015](docs/adr/0015-synthetic-ocr-evaluation.md) |

## 12-week roadmap

| Phase | Weeks | Deliverables |
| --- | --- | --- |
| Java core | 1-4 | Policy + Payment, PostgreSQL, Redis lock, outbox + Kafka, unit/integration tests (Testcontainers) |
| AI service | 5-8 | Invoice OCR, Claim RAG + Fraud Score, cross-sell, REST/Kafka integration with Java |
| DevOps + portfolio | 9-12 | Multi-stage Docker, Kubernetes, GitHub Actions, Prometheus/Grafana, portfolio README |

## Documentation

Design documents and ADRs are written in Vietnamese.

- [Architecture](docs/architecture.md)
- [Payment & Policy database schema](docs/database-schema.md)
- [Mock data for the claim assessment flow](docs/claim-mock-data.md)
- [ADRs](docs/adr/)

## About the data

All data in `mock-data/` is **fictional**: names, tax codes, policy numbers and licence plates are made up. Real customer data must never be committed or sent to a free-tier LLM (see ADR-0009).
