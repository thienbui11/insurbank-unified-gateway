# InsurBank Unified Gateway

[![End-to-end tests](https://github.com/thienbui11/insurbank-unified-gateway/actions/workflows/e2e.yml/badge.svg?branch=main)](https://github.com/thienbui11/insurbank-unified-gateway/actions/workflows/e2e.yml)
[![Kubernetes](https://github.com/thienbui11/insurbank-unified-gateway/actions/workflows/k8s-ci.yml/badge.svg?branch=main)](https://github.com/thienbui11/insurbank-unified-gateway/actions/workflows/k8s-ci.yml)

A bank sells insurance and collects the premiums from its customers' accounts; the insurer assesses their claims and pays them. This project simulates that business (*bancassurance*) and is built so that **nobody is charged twice, even when a service dies in the middle of a payment**. AI reads the invoices and assesses the claims; Java code decides the money.

**Java 21 · Spring Boot 3.5 · Kafka + Avro · PostgreSQL · Redis · Keycloak · Python 3.12 + FastAPI · Kubernetes · Prometheus + Grafana**

## What is proven

| Promise | How it was tested |
| --- | --- |
| **Never charge twice** | On Kubernetes, every Payment process was killed after the bank had taken the money but before Payment had recorded it. In five runs this caught 15 premiums. None was debited again. Evidence: [Kubernetes scenarios](infra/k8s/README.md#proof-that-no-premium-is-charged-twice) |
| **Never pay above the limit** | 50 threads approved two claims at once, for 21,000,000 VND in total, with 8,000,000 VND of the yearly limit left. Exactly 8,000,000 VND was approved. Evidence: [`ClaimApprovalApiIT`](services/policy-service/src/test/java/com/insurbank/policy/adapter/in/web/ClaimApprovalApiIT.java) |
| **Never lose an event** | Kafka was stopped just as two premiums were sent for collection. An alert fired after 2 min 25 s, and once Kafka was back each premium was collected exactly once. Evidence: [Fault report](docs/evals/2026-12-observability-week11.md) |
| **AI never decides money** | An invoice told the AI to approve 50,000,000 VND and set the fraud score to 0. The text was flagged, code still computed 960,000 VND, and the claim waited for a person. Evidence: [Demo report](docs/evals/2026-12-claim-demo-week10.md), case E3 |

The checks were tested too: the Kubernetes scenarios turn red when a second debit is planted or the recovery job is switched off.

## How it works

```mermaid
flowchart LR
    C([Browser]) --> GW[API Gateway<br/>login, rate limits]
    GW --> POL[Policy Service<br/>premiums, claim decisions]
    GW --> PAY[Payment Service<br/>debits and payouts]
    POL <-->|events| K[[Kafka + Avro]]
    K <-->|events| PAY
    POL -->|read invoice, assess claim| AI[AI Service<br/>Python]
    POL -->|account behaviour| PAY
    PAY --> B[(Bank, simulated)]
```

Collecting one premium:

1. Policy finds an installment that is due and saves a `PremiumDue` event in the same transaction as its own change. A relay sends it to Kafka.
2. Payment records that it is about to debit. A unique index allows one active payment per installment.
3. Payment calls the bank with no database transaction open.
4. Payment saves the result and the next event together. If the bank did not answer, the payment becomes `UNKNOWN` and is **never sent again**; a job asks the bank what happened.
5. Policy marks the installment paid, or schedules a retry.

A claim starts with a photo of an invoice. AI reads it, cites the policy clauses and proposes an amount. Policy checks the limit and the fraud score, then approves the claim, rejects it or leaves it to a reviewer. Payment pays an approved claim once.

## Decisions worth a question

| Question | Short answer | Record |
| --- | --- | --- |
| Why not call the bank inside the transaction? | A slow bank would hold every database connection, and a rollback does not bring money back | [0007](docs/adr/0007-auto-debit-two-short-transactions.md) |
| What if the Redis lock is lost? | It only reduces contention. The unique index keeps the promise: 50 threads without the lock still debit once | [0006](docs/adr/0006-idempotency-and-locking.md) |
| Can one invoice be paid under two policies? | No. Two policies are two different locks, so the rule is a unique index on the invoice itself | [0017](docs/adr/0017-one-payout-per-invoice.md) |
| Can the LLM approve a claim? | No. Its output has no amount and no decision. Code computes the fraud score, and the LLM adds at most 10 of 100 points | [0010](docs/adr/0010-deterministic-fraud-score.md) |
| How do events change safely? | CI blocks changes the Schema Registry accepts, such as dropping the decimals of an amount: an old consumer would read 500,000 VND as 5,000 | [0019](docs/adr/0019-two-way-event-compatibility.md), [0020](docs/adr/0020-producers-write-with-their-own-schema.md) |
| How is a bad release rolled back? | Only the pods go back. Every migration must work with the previous version of the code, so the database stays | [0021](docs/adr/0021-stateless-services-on-kubernetes.md) |

All [21 decision records](docs/adr/README.md) are in the repository. Like the other design documents, they are written in Vietnamese.

## What this is not

- **Not connected to a real bank.** The bank is simulated, and every person, policy and invoice is [fictional](mock-data/README.md).
- **Not sized for production.** It runs on one Kafka broker and one Kubernetes node. Correctness under failure was tested; throughput was not.
- **Not a measure of AI accuracy.** Decisions and amounts matched on the 12 sample claims, but the invoices are synthetic, and real photos may score lower.
- **Not fast without a GPU.** The local model needs about 10 minutes to read one invoice on a laptop.
- **Not complete.** Issuing policies and cross-selling have no code yet.

## Run it

| To | Run | Needs |
| --- | --- | --- |
| See the money flows proven end to end | `make e2e` (about 8 minutes) | Docker, Java 21, Maven |
| Kill pods while premiums are collected | [Kubernetes guide](infra/k8s/README.md#run-it) | Docker, k3d, kubectl, Python |
| Submit and review a claim in the browser | [Claim demo runbook](docs/demo/README.md) | Docker, Java 21, Maven, uv, and Ollama or a Gemini key |
| Develop a service | [Local setup](infra/README.md#run-locally) | Docker, Java 21, Maven, uv |

## Repository

Each service is built and deployed on its own, and no service reads another one's database. In the Java services the domain code imports no framework, and an ArchUnit test fails the build if it does.

| Path | Content |
| --- | --- |
| [`services/payment-service`](services/payment-service/README.md) | Debits, payouts, idempotency, reconciliation with the bank |
| [`services/policy-service`](services/policy-service/README.md) | Premium schedules, retries and lapses, claim decisions |
| [`services/api-gateway`](services/api-gateway/README.md) | Login with Keycloak (tokens never reach the browser), rate limits, claim page |
| [`services/ai-intelligent-service`](services/ai-intelligent-service/README.md) | Invoice reading, clause retrieval, fraud score, evaluation results |
| [`contracts`](contracts/README.md) | Event and API contracts: the only thing Java and Python share |
| [`tests/e2e`](tests/e2e/README.md) | The real Java services, two processes each, on real Kafka, PostgreSQL and Redis |
| [`infra`](infra/README.md) | Docker Compose, Kubernetes, [monitoring with screenshots](infra/observability/README.md) |
| [`docs`](docs/) | [Architecture](docs/architecture.md), [database schema](docs/database-schema.md), decision records, test reports |
