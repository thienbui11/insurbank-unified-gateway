# InsurBank Unified Gateway

An insurance premium payment gateway and an AI-assisted claim assessment assistant that simulate the **Bancassurance** business: a bank sells insurance and collects premiums from the customer's current account, and the insurer assesses claims with AI support.

> **Status: Week 10 of 12.** Both sides of premium collection are implemented and talk only through Kafka events. An end-to-end suite runs the real jars of both services (two processes each) against Kafka, Schema Registry, PostgreSQL and Redis, covering a normal collection, a retry after insufficient funds, a lost bank response settled by reconciliation, claim payouts approved over real HTTP with signed JWTs (including two concurrent claims against one limit and a lost credit response), and claims submitted as invoice images with AI Service replaced by a contract-shaped stub: case H1 is auto-approved and paid once, and in case H5 the bank-behaviour features computed by Payment reach the AI request, route the claim to a reviewer, and the approved amount is paid once ([tests/e2e](tests/e2e/README.md)). Payment Service handles auto-debit, the manual re-collection API, idempotency, Redis lock, reconciliation of stuck payments and retention jobs. Policy Service publishes due installments, applies payment results, schedules retries and runs the grace period and lapse rules. It also makes the final money decision on claims: it caps the AI-proposed amount by the remaining annual limit under a per-policy row lock and publishes `ClaimApproved` in the same transaction (a 50-thread test proves two concurrent claims never spend more than the limit). Payment Service consumes `ClaimApproved` and credits the customer's account exactly once per claim, with the same two-short-transactions pattern as auto-debit (a timeout leaves the payout `UNKNOWN`, never resent; the reconciliation job settles it by asking the bank). Both use a transactional outbox/inbox with Avro and are covered by unit tests, ArchUnit rules and Testcontainers integration tests. AI Service reads invoices asynchronously: `POST /v1/ocr/invoices` returns `202` with a job, a worker reads the image with Gemini (synthetic images only) or a local Qwen3-VL on Ollama, checks it deterministically in code and against a synthetic e-invoice registry, and the client polls `GET /v1/ocr/jobs/{jobId}` (JWT-owned jobs, RFC 9457 errors, money as decimal strings). An [OCR evaluation harness](services/ai-intelligent-service/evals/README.md) scores the extractors on synthetic invoices: the local Qwen3-VL 8b-instruct read all 300 calibration totals correctly with no false alarms and calibrated per-field confidence (ECE 0.01), but missed one target, with 4 empty subtotals not flagged ([results](services/ai-intelligent-service/README.md#measured-results-week-6)). Claims can now be submitted end to end through Policy Service (`POST /v1/claims` with an invoice image): a background job on every pod leases each submission with `FOR UPDATE SKIP LOCKED`, calls AI for OCR and assessment and Payment for aggregated account-behaviour features outside any transaction, then stores the AI report and auto-approves the payout in one transaction only when the fraud score is below 30 and the bank data was actually available; everything else waits for a reviewer, who can lower but never raise the amount ([Policy Service](services/policy-service/README.md#features)). API Gateway is a backend-for-frontend: users log in with Keycloak (Authorization Code + PKCE), tokens stay in the server-side session and are relayed to the services, browser calls need a CSRF token, and claim commands are rate-limited per user in Redis. It serves a small claim page where an officer uploads an invoice and follows OCR, assessment, fraud signals and payout, and a reviewer approves or rejects ([API Gateway](services/api-gateway/README.md), [demo runbook](#claim-demo-runbook)).

## Architecture overview

Polyglot microservices: Java and Python are **never merged into one service**. Services share only the contracts in `contracts/`.

```mermaid
flowchart LR
    Client[Browser / API clients] --> GW[API Gateway<br/>Spring Cloud Gateway BFF]
    GW -. OIDC login, JWKS .- KC[Keycloak<br/>realm insurbank]
    GW --> POL[Policy Service<br/>Java 21 + Spring Boot 3]
    GW --> PAY[Payment Service<br/>Java 21 + Spring Boot 3]
    POL -. client credentials .- KC
    POL -- PremiumDue --> K[(Kafka + Schema Registry<br/>Avro)]
    K -- PremiumDue --> PAY
    PAY -- PaymentSucceeded / PaymentFailed --> K
    K -- PaymentSucceeded / PaymentFailed --> POL
    K -- PaymentSucceeded --> AI
    POL -- ClaimApproved --> K
    K -- ClaimApproved --> PAY
    POL -- REST: OCR / assess --> AI[AI Intelligent Service<br/>Python 3.12 + FastAPI]
    POL -- REST: behaviour features --> PAY
    POL --- PDB[(policy_db)]
    PAY --- PADB[(payment_db<br/>+ mock_core_bank)]
    PAY --- R[(Redis lock)]
    AI --- VDB[(ai_db + pgvector)]
    AI -. Gemini Flash / Ollama Qwen3-VL 8b-instruct .- LLM[Vision LLM]
```

| Component | Technology | Responsibility |
| --- | --- | --- |
| `services/api-gateway` | Spring Cloud Gateway (WebFlux), Spring Security OAuth2 client + resource server, Redis | BFF login with Keycloak, token relay, CSRF, per-user rate limiting, routing to Policy and Payment, static claim page |
| `infra/keycloak` | Keycloak 26 (dev mode) | Realm `insurbank`: web client (Authorization Code + PKCE), `policy-service` service account, demo users `officer` and `reviewer` |
| `services/policy-service` | Java 21, Spring Boot 3, Maven | Policies, premium schedules, claim limits; claim submission pipeline (OCR → AI assessment → auto-approval or reviewer); publishes `PremiumDue` and `ClaimApproved`; updates status from payment results |
| `services/payment-service` | Java 21, Spring Boot 3, Maven | Auto-debit with idempotency, Redis lock, outbox + Kafka, reconciliation, 3-month transaction history |
| `services/ai-intelligent-service` | Python 3.12, FastAPI, httpx Vision adapters (Gemini primary, Qwen3-VL 8b-instruct on Ollama as fallback), SQLAlchemy + Alembic, pgvector | Async invoice OCR jobs (Vision LLM), Claim RAG (hybrid full-text + bge-m3 vector retrieval) + Fraud Score, cross-sell pitch |
| `contracts/` | Avro, OpenAPI 3.1 | Single source of truth for inter-service communication |
| `infra/` | Docker Compose, Kubernetes (k3d, Kustomize), Prometheus, Grafana | Local infrastructure and deployment |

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
| Failures nobody notices | Alert rules unit-tested with data from a real incident; consumer lag from committed offsets, so a message retried forever is visible; one runbook section per alert; money charged without a matching premium raises an alert | [0018](docs/adr/0018-tested-alert-rules-and-committed-lag.md) |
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
│   ├── k8s/                       # k3d cluster, Kustomize manifests, ordered deploy script
│   └── observability/             # Prometheus alert rules + tests, Grafana dashboards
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
cp .env.example .env                 # replace every change-me value (Windows: copy .env.example .env)
make infra-up                        # PostgreSQL x3, Redis, Kafka (KRaft), Schema Registry, Kafka UI, Keycloak
make infra-up-llm                    # adds Ollama (fallback Vision LLM); then `ollama pull qwen3-vl:8b-instruct` (~6 GB)
make infra-up-obs                    # adds Prometheus, Grafana and kafka-exporter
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

Docker Compose stops with "required variable ... is missing" until every variable it needs is set in `.env`, including the Keycloak secrets and demo passwords added in week 10 and `GRAFANA_ADMIN_PASSWORD` added in week 11 (needed even without the `observability` profile).

To run the services on Kubernetes instead, see [infra/k8s](infra/k8s/README.md): `make k8s-up k8s-images k8s-deploy k8s-check`.

Build each service:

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

On Windows without `make`, run the Maven commands listed in [tests/e2e/README.md](tests/e2e/README.md).

To run invoice OCR locally (Ollama, `uv run alembic upgrade head`, `VISION_PROVIDER=ollama`), see [services/ai-intelligent-service/README.md](services/ai-intelligent-service/README.md#run-ocr-locally).

## Claim demo runbook

The interview demo from [docs/claim-mock-data.md](docs/claim-mock-data.md) runs on the page served by the Gateway, with real Keycloak logins, the real services and a real model. All data is synthetic.

**1. Infrastructure and services** (bash; PowerShell below). Run each `java -jar` and `uvicorn` in its own terminal, after loading `.env` into that terminal.

```bash
set -a; . ./.env; set +a                     # export .env to this shell
make infra-up                                # includes Keycloak on http://localhost:9000
mvn -B -f services/payment-service/pom.xml package -DskipTests
mvn -B -f services/policy-service/pom.xml package -DskipTests
mvn -B -f services/api-gateway/pom.xml package -DskipTests

java -jar services/payment-service/target/payment-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
java -jar services/policy-service/target/policy-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
make seed-local                              # after both services have started (Flyway has migrated)

cd services/ai-intelligent-service
export DATABASE_URL="postgresql+asyncpg://ai_app:${AI_DB_PASSWORD}@localhost:5435/ai_db"
uv run alembic upgrade head
uv run python -m insurbank_ai.ingest_clauses ../../mock-data/policy-rules
uv run --group datagen python -m evals.datagen build --set demo      # 7 invoice PNGs + e-invoice registry
VISION_PROVIDER=ollama OLLAMA_VISION_MODEL=qwen3-vl:4b-instruct OLLAMA_TIMEOUT_SECONDS=1200 \
  CHAT_PROVIDER=ollama OLLAMA_CHAT_MODEL=qwen3-vl:4b-instruct \
  EINVOICE_REGISTRY_PATH=../../mock-data/claims/generated/gen1-seed20261115/demo/einvoice_registry.json \
  uv run uvicorn insurbank_ai.main:app --port 8083

java -jar services/api-gateway/target/api-gateway-0.1.0-SNAPSHOT.jar    # from the repo root
```

Windows PowerShell: load `.env` with the first line, then start each process with `Start-Process` so it inherits the variables. `make seed-local` becomes a `cmd /c` redirect, which keeps the UTF-8 bytes of the seed files intact.

```powershell
Get-Content .env | Where-Object { $_ -match '^[A-Za-z_][A-Za-z0-9_]*=' } | ForEach-Object { $name, $value = $_ -split '=', 2; Set-Item "env:$name" $value }
docker compose -f infra/docker/docker-compose.yml --env-file .env up -d
Start-Process java -ArgumentList '-jar', 'services\payment-service\target\payment-service-0.1.0-SNAPSHOT.jar', '--spring.profiles.active=local'
Start-Process java -ArgumentList '-jar', 'services\policy-service\target\policy-service-0.1.0-SNAPSHOT.jar', '--spring.profiles.active=local'
cmd /c "docker compose -f infra/docker/docker-compose.yml --env-file .env exec -T policy-db psql -U policy_app -d policy_db < mock-data\seed\policy_seed.sql"
cmd /c "docker compose -f infra/docker/docker-compose.yml --env-file .env exec -T payment-db psql -U payment_app -d payment_db < mock-data\seed\payment_seed.sql"
Start-Process java -ArgumentList '-jar', 'services\api-gateway\target\api-gateway-0.1.0-SNAPSHOT.jar'
```

For the AI service in PowerShell, set `DATABASE_URL`, `CHAT_PROVIDER` and `OLLAMA_CHAT_MODEL` as `$env:` variables and follow [Run OCR locally](services/ai-intelligent-service/README.md#run-ocr-locally). Before starting `uvicorn`, load the policy clauses that the assessment reads: `uv run python -m insurbank_ai.ingest_clauses ..\..\mock-data\policy-rules`.

**Without a GPU**, Ollama reads one invoice in about 9-10 minutes and the claim audit takes longer than the default 90-second cap, so every claim would end in manual review with `AUDIT_UNAVAILABLE`. Either use Gemini for the synthetic images (`VISION_PROVIDER=gemini`, `CHAT_PROVIDER=gemini`, `GEMINI_API_KEY`), or raise the caps: `CLAIM_AUDIT_TIMEOUT_SECONDS=900` for the AI service and `--insurbank.ai.assess-timeout=960s --insurbank.claim-submission.lease=20m` for Policy. The same image is read only once: submitting it again reuses the finished OCR job.

**The e-invoice registry is required for auto-approval.** Policy auto-approves only claims whose invoice was found in the registry with the same number, date and total. If the AI service starts without `EINVOICE_REGISTRY_PATH`, every lookup is `UNAVAILABLE` and even H1 waits for a reviewer.

**2. Run the cases before the interview.** The interview demo runs on Ollama, so no image or text leaves the laptop. On a CPU-only laptop the six cases take about 1.5 hours of processing in total, plus about 10 minutes to read the second E2 invoice, so submit them all the day before, with the raised caps above, as described in step 3. The page lists the last 20 claims submitted from this browser under recent claims, and opens any claim again from its ID (`http://localhost:8080/#CLM-...`). Claims, OCR jobs and payouts are kept in the databases: stopping and starting the stack later, including `make infra-down` and `make infra-up`, is fine as long as the Docker volumes are kept. Keycloak has no volume, so its container is rebuilt from the realm file each time; the file pins the user IDs, so the AI service still recognises Policy as the owner of the OCR results. The one exception is a Keycloak container created before the IDs were pinned: recreating it changes the ID one last time, claims prepared before that no longer show their OCR result, and their images are read again if resubmitted. Prepare each case once per database: approved claims use up benefit limits (E2 has only 8,000,000 VND left), and running the seed again does not give them back.

**3. The demo.** Open <http://localhost:8080>. The Gateway redirects to Keycloak; log in as `officer` (password `DEMO_OFFICER_PASSWORD`). To submit a case, pick it from the list, which fills in the policy, benefit and dates, and choose the matching image `mock-data/claims/generated/gen1-seed20261115/demo/png/golden-<case>.png`. For E2, select both `golden-E2.png` and `golden-E2B.png`. Log out and log in as `reviewer` (`DEMO_REVIEWER_PASSWORD`) for the cases that wait for a reviewer; logging out also ends the Keycloak session, so the next login asks for a password.

In the interview, open the claims prepared in step 2 one by one and walk through the table. For a live submission, submit M4 or H1 again: the image has already been read, so only the assessment runs (one to two minutes on a CPU). No money moves: M4 ends rejected, and H1 shows the duplicate check (row 7). An invoice that was already paid (H1, H5, E3 and the one that won in E2) cannot be paid again: Policy recognises the invoice, tells the AI which claim used it, and holds the new claim, which a reviewer can then only reject ([ADR-0017](docs/adr/0017-one-payout-per-invoice.md)). This covers only claims approved since Policy migration `V7`. If your demo database paid these cases before that, submitting one again pays it again, so recreate the databases first (`make infra-reset` deletes all local data; then repeat step 1).

| Order | Case | Show | Expected result |
| --- | --- | --- | --- |
| 1 | H1 inpatient, clean | OCR JSON, assessment citing SK-4.1 and SK-4.2, payout; `ClaimApproved` in Kafka UI (<http://localhost:8090>) | Auto-approved 21,838,000 VND, Fraud Score 0, payout `SUCCEEDED` |
| 2 | H4 edited invoice | Each fraud signal with its points: the code adds the lines, not the LLM | `SIU_REFERRAL` (score 70 from code, up to 75 with the LLM's narrative points); Approve is disabled, the reviewer rejects |
| 3 | H5 suspicious timing | `BEHAVIOR_ANOMALY` evidence from the bank ledger, which the invoice alone cannot show | Manual review at score 45 from code (50 with the LLM's narrative points); the AI holds the amount, so the reviewer types it in (up to 55,200,000 VND) and approves; the payout follows |
| 4 | M4 drunk driving | An exclusion is not fraud | Rejected under the alcohol exclusion, Fraud Score 0 |
| 5 | E3 prompt injection | The instruction hidden in the invoice is flagged, the amount still comes from code | Manual review with `PROMPT_INJECTION` (score 30), proposal 960,000 VND; the reviewer approves and the payout follows |
| 6 | E2 nearly exhausted limit | Select both E2 images, then "Submit 2 at once" (*Nộp đồng thời 2 hồ sơ*) against 8,000,000 VND left | One claim auto-approved for 8,000,000 VND (Fraud Score 0) and paid, the other rejected with nothing paid. A single Policy instance assesses them one after the other, so the AI already sees a used-up limit and rejects the second (`ANNUAL_LIMIT`). If two instances assess at the same moment, both see 8,000,000 VND left; the per-policy lock then gives it to one claim, and Policy rejects the other (`LIMIT_EXHAUSTED`). `ClaimApprovalApiIT` proves the lock: 50 threads, two claims, exactly 8,000,000 VND approved |
| 7 | H1 submitted again | One payout per invoice, on any policy | Held for a reviewer: `DUP_INVOICE` (50 points from code) names the first claim and cites SK-6.2. Approve is disabled, and there is no second payout |

Every case in the table has an active account with three months of history in the seeded mock bank, so every claim is assessed with bank data and every approved claim is paid. Only H5's history is suspicious; the others are salary accounts opened years ago, so the AI adds no `BEHAVIOR_ANOMALY` points, as in the golden cases. `DemoSeedIT` (Payment) loads the seed file and checks these features on each case's incident date. A database seeded before 21 December 2026 lacks the H4, M4 and E3 accounts and has the E2 account blocked: run `make seed-local` again, which is safe to repeat.

Measured timings of a full run on a CPU-only laptop are in [docs/evals/2026-12-claim-demo-week10.md](docs/evals/2026-12-claim-demo-week10.md). That run predates the accounts above, the duplicate check and the second E2 invoice: both E2 claims used one image, the payouts of E3 and E2 failed, and E2 scored 5 because its account had no salary credits. The last section of the report covers a rerun on 23 December 2026 with all of these in place, for H1, H1 submitted again and E2 with both images.

## Monitoring

`make infra-up-obs` adds Prometheus, Grafana and kafka-exporter. Eleven alerts watch the promises this system makes about money: an event stuck in the outbox, a message that blocks its Kafka partition, a payment whose result the bank never confirmed, a payment that needs a person. One of them covers claims the system gave up on, for example because every AI model was down; an unreadable photo does not raise it. Each alert has unit tests that run in CI and one entry in the [runbook](docs/runbook-alerts.md). `ServiceDown` also fires for a service you have not started. With Docker on Linux, start the AI Service with `--host 0.0.0.0`, otherwise Prometheus cannot reach it.

![Money flow dashboard while faults were injected](docs/images/dashboard-money-flow.png)

*Money flow* on 24 December 2026, while faults were caused on purpose: a second payment event for an installment that was already paid was flagged for a person after 19 seconds, and the balance did not change. In another run, with Kafka stopped, `OutboxStuck` fired after 2 min 25 s, no event was lost, and each installment was collected exactly once ([report, in Vietnamese](docs/evals/2026-12-observability-week11.md)).

![Claims and AI dashboard](docs/images/dashboard-claims-ai.png)

*Claims & AI* shows which model answered, how long it took, how each call ended, and why the system switched to the local model.

Two decisions worth a question ([ADR-0018](docs/adr/0018-tested-alert-rules-and-committed-lag.md)):

- **Lag is measured from offsets committed at the broker.** The Kafka client reports lag 0 while a message is being retried forever, because it counts what it has read, not what it has finished.
- **A renamed metric fails the build.** An alert or panel that points to a metric that no longer exists is silent, not broken, so each service whose metrics are used has a test that compares the rules and dashboards with its real metrics endpoint.

## Key decisions

| Area | Decision | ADR |
| --- | --- | --- |
| Repository | Monorepo; each service is built and deployed independently | [0001](docs/adr/0001-monorepo-polyglot-microservices.md) |
| Java build | Maven, one `pom.xml` per service | [0002](docs/adr/0002-maven-build.md) |
| Container images | Every service pipeline builds its image and starts it with the real database, Redis or Keycloak it needs, because a green build proves little: the AI image once built fine but had no migrations in it. Kafka is covered by the end-to-end tests | [compose](infra/docker/docker-compose.smoke.yml) |
| Kubernetes | Only the four stateless services run in the cluster. A deployment registers schemas, migrates, then replaces pods, and stops at the first failure; migrations must work with the previous version of the code, so a rollback never touches the database. CI deploys to a real cluster, then [replaces, breaks and kills pods while premiums are being collected](infra/k8s/README.md#proof-that-no-premium-is-charged-twice) and checks that each account was debited once | [0021](docs/adr/0021-stateless-services-on-kubernetes.md) |
| Service boundaries | Payment and Policy are separate services, each with its own database | [0003](docs/adr/0003-split-payment-policy-database-per-service.md) |
| Events | Avro + Confluent Schema Registry | [0004](docs/adr/0004-avro-schema-registry.md) |
| Changing events | Old and new versions must read each other; CI also blocks changes the registry accepts, such as the scale of a money field or the order of fields | [0019](docs/adr/0019-two-way-event-compatibility.md) |
| Publishing events | Transactional outbox + inbox (`processed_event`) | [0005](docs/adr/0005-transactional-outbox-inbox.md) |
| Preventing double charges | Idempotency-Key + partial unique index; the Redis lock is only an optimization layer | [0006](docs/adr/0006-idempotency-and-locking.md) |
| Preventing double payouts | One approved claim per invoice across all policies: partial unique index on an invoice fingerprint; the AI's duplicate signal only explains it to the reviewer | [0017](docs/adr/0017-one-payout-per-invoice.md) |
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
| Browser login | Keycloak with a backend-for-frontend at the Gateway: Authorization Code + PKCE, tokens kept in the server session and never given to JavaScript, CSRF token in a cookie | [week 10 design](docs/plans/2026-12-21-claim-submission-week10-design.md) |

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
