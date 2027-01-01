# Infrastructure

| Folder | Content |
| --- | --- |
| [`docker/`](docker/) | Docker Compose files for local development, the Kubernetes setup and the image checks |
| [`k8s/`](k8s/README.md) | The four services on a k3d cluster: `make k8s-up k8s-images k8s-deploy k8s-check` |
| [`keycloak/`](keycloak/) | Realm `insurbank`: web client, service account, demo users `officer` and `reviewer` |
| [`observability/`](observability/README.md) | Prometheus alert rules and their tests, Grafana dashboards |

## Run locally

Run every command from the repository root. Requirements: Docker 24+, Java 21, Maven 3.9+, Python 3.12, [uv](https://docs.astral.sh/uv/).

```bash
cp .env.example .env                 # replace every change-me value (Windows: copy .env.example .env)
make infra-up                        # PostgreSQL x3, Redis, Kafka (KRaft), Schema Registry, Kafka UI, Keycloak
make infra-up-llm                    # adds Ollama (fallback Vision LLM); then `ollama pull qwen3-vl:8b-instruct` (~6 GB)
make infra-up-obs                    # adds Prometheus, Grafana, kafka-exporter and Jaeger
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
| Schema Registry | 8085 | Avro, FULL compatibility |
| Kafka UI | 8090 | Browse topics and messages |
| Keycloak 26 | 9000 | Realm `insurbank` imported from `infra/keycloak/insurbank-realm.json` on first start; admin console with `KEYCLOAK_ADMIN_USER` / `KEYCLOAK_ADMIN_PASSWORD` |
| Ollama | 11434 | `llm` profile |
| Prometheus | 9090 (localhost only) | `observability` profile; firing alerts at <http://localhost:9090/alerts> |
| Grafana | 3000 (localhost only) | `observability` profile; dashboards *Money flow* and *Claims & AI*, user `admin` with `GRAFANA_ADMIN_PASSWORD` |
| Jaeger | 16686, 4318 (localhost only) | `observability` profile; traces at <http://localhost:16686>, kept in memory. Services send them only when [tracing is on](#follow-one-transaction) |

Docker Compose stops with "required variable ... is missing" until every variable it needs is set in `.env`, including the Keycloak secrets, the demo passwords and `GRAFANA_ADMIN_PASSWORD` (needed even without the `observability` profile).

## Follow one transaction

Tracing is off by default. Start the services with this variable and Jaeger shows one premium as one trace, from the moment Policy asks for it to the moment Policy records it as paid:

```bash
MANAGEMENT_OTLP_TRACING_ENDPOINT=http://localhost:4318/v1/traces
```

Open <http://localhost:16686>, pick `policy-service`, and search by tag: `installment_id=<premium_schedule.id>`, or `correlation_id=<claim id>` for a payout. The bar named `outbox …` is the time the event waited in the database; `bank.debit` and `bank.credit` carry the bank's answer. Every log line prints the same ids: `[trace=… span=… corr=…]`. If Jaeger is down, traces are lost and nothing else changes ([ADR-0025](../docs/adr/0025-trace-transactions-across-services.md)).

The API Gateway, the claim job and the AI Service do not send traces yet.

## Build and test

```bash
make build-payment     # mvn -f services/payment-service verify (needs Docker for Testcontainers)
make build-policy
make build-gateway
make test-ai           # uv run pytest in services/ai-intelligent-service
make e2e               # package Payment + Policy, then run tests/e2e (needs Docker, not infra-up)
make observability-test   # unit-test the alert rules, check dashboards and runbook (needs Docker)
make contracts-test    # compare the event contracts with origin/main
make image-smoke SERVICE=payment-service   # build one image and start it with the database, Redis or Keycloak it needs
```

On Windows without `make`, run the Maven commands listed in [tests/e2e/README.md](../tests/e2e/README.md).

To run invoice OCR locally (Ollama, `uv run alembic upgrade head`, `VISION_PROVIDER=ollama`), see [services/ai-intelligent-service/README.md](../services/ai-intelligent-service/README.md#run-ocr-locally).

## Container images

Every service pipeline builds its image and starts it with the real database, Redis or Keycloak it needs ([docker-compose.smoke.yml](docker/docker-compose.smoke.yml)), because a green build proves little: the AI image once built fine but had no migrations in it. Kafka is covered by the [end-to-end tests](../tests/e2e/README.md).
