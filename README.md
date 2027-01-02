# InsurBank Unified Gateway

[![End-to-end tests](https://github.com/thienbui11/insurbank-unified-gateway/actions/workflows/e2e.yml/badge.svg?branch=main)](https://github.com/thienbui11/insurbank-unified-gateway/actions/workflows/e2e.yml)
[![Kubernetes](https://github.com/thienbui11/insurbank-unified-gateway/actions/workflows/k8s-ci.yml/badge.svg?branch=main)](https://github.com/thienbui11/insurbank-unified-gateway/actions/workflows/k8s-ci.yml)

A bank sells insurance and collects the premiums from its customers' accounts; the insurer assesses and pays their claims. This project simulates that business (*bancassurance*) and is built so that **nobody is charged twice, even when a service dies in the middle of a payment**. AI reads the invoices and helps assess the claims; code calculates every amount, and the Java side has the last word.

**Java 21 · Spring Boot 3.5 · Kafka + Avro · PostgreSQL · Redis · Keycloak · Testcontainers · Kubernetes · Prometheus + Grafana · OpenTelemetry + Jaeger · Python 3.12 + FastAPI · Gemini / Qwen3-VL · RAG on pgvector**

![Demo in five steps. An invoice for 1,200,000 VND carries small print telling the AI to approve 50,000,000 VND and set the fraud score to 0. The AI reads the photo, and the claim page draws the money as a band of threads. Code flags the small print, scores it 30 and proposes 960,000 VND after the customer's 20% share. The band stops at a gate until a reviewer approves. 960,000 VND is paid.](docs/images/claim-prompt-injection.gif)

*Built from screenshots of the running system, with the model on a laptop without a GPU. Waiting time is cut: 11 minutes to read the invoice, then 2 to assess it. The app is in Vietnamese. [Run the demo](docs/demo/README.md).*

## What is proven

| Promise | How it was tested |
| --- | --- |
| **Never charge twice** | On Kubernetes, every Payment process was killed after the bank had taken the money but before Payment had recorded it. In five runs this hit 15 premiums. None was debited again. Evidence: [Kubernetes scenarios](infra/k8s/README.md#proof-that-no-premium-is-charged-twice) |
| **Never pay above the limit** | 50 threads approved two claims at once, for 21,000,000 VND, with 8,000,000 VND of the yearly limit left. Exactly 8,000,000 VND was approved. Evidence: [`ClaimApprovalApiIT`](services/policy-service/src/test/java/com/insurbank/policy/adapter/in/web/ClaimApprovalApiIT.java), and the [end-to-end test](tests/e2e/README.md#scenarios) for the payout |
| **Never lose an event** | Kafka was stopped just as two premiums were sent for collection. An alert fired after 2 min 25 s, and once Kafka was back each premium was collected exactly once. Evidence: [fault report](docs/evals/2026-12-observability-week11.md) (Vietnamese) |
| **The model never sets the amount** | [An invoice](mock-data/claims/invoices/E3.json) told the AI to approve 50,000,000 VND and set the fraud score to 0. The text was flagged, code still calculated 960,000 VND, and the claim waited for a person. Evidence: [demo report](docs/evals/2026-12-claim-demo-week10.md), case E3 (Vietnamese) |

The Kubernetes checks were tested too: they turn red when the recovery job is off or the bank forgets a debit.

## How it works

```mermaid
flowchart TB
    C([Browser]) --> GW[API Gateway<br/>login, rate limits]
    GW --> POL[Policy Service<br/>premiums, claim decisions]
    GW --> PAY[Payment Service<br/>debits and payouts]
    POL <-->|events| K[[Kafka + Avro]]
    K <-->|events| PAY
    POL -->|read invoice, assess claim| AI[AI Service<br/>Python]
    POL -->|summary of account history| PAY
    PAY --> B[(Bank, simulated)]
```

Collecting one premium:

1. Policy finds an installment (one scheduled premium payment) that is due and saves a `PremiumDue` event in the same transaction as its own change. A background job sends the event to Kafka.
2. Payment records that it is about to debit. A unique index allows one active payment per installment.
3. Payment calls the bank with no database transaction open.
4. Payment saves the result and the next event together. If the bank does not answer, or the process dies, the debit is **not repeated**: a job asks the bank what happened. A new payment is made only if the bank never received the first one and it has expired.
5. Policy marks the installment paid, or schedules a retry.

A claim starts with a photo of an invoice. The model reads it and sorts its lines; rules in AI Service then apply the policy clauses, score the fraud risk and calculate a proposed amount. Policy caps it at the remaining limit, then approves the claim, rejects it or leaves it to a reviewer. Payment pays an approved claim at most once.

## Decisions worth a question

| Question | Short answer | Record |
| --- | --- | --- |
| Why not call the bank inside the transaction? | A slow bank would hold every database connection, and a rollback does not bring money back | [0007](docs/adr/0007-auto-debit-two-short-transactions.md) |
| What if the Redis lock is lost? | It only reduces contention. The unique index keeps the promise: 50 threads without the lock still debit once. While Redis is down, collection waits | [0006](docs/adr/0006-idempotency-and-locking.md) |
| Can one invoice be paid under two policies? | Not if its number could be read. Two policies are two locks, so a unique index guards the invoice itself | [0017](docs/adr/0017-one-payout-per-invoice.md) |
| Can one person submit a claim and approve it? | No, even with both roles. Policy compares the reviewer with the submitter, and database constraints hold the rule for old pods during a rollout | [0022](docs/adr/0022-submitter-never-decides-own-claim.md) |
| What if the bank rejects a claim payout? | An alert stays on until a reviewer retries it. A retry is a new bank instruction, and the database allows one live payout per claim: 50 people pressing at once still pay once | [0023](docs/adr/0023-retry-failed-claim-payouts.md) |
| Can the LLM approve a claim? | No. It returns no amount and no decision, and its own opinion adds at most 10 of 100 fraud points. Automatic approval also needs an invoice that matches the e-invoice registry | [0010](docs/adr/0010-deterministic-fraud-score.md) |
| How do events change safely? | CI blocks changes the Schema Registry accepts, such as dropping the decimals of an amount: an old consumer would read 500,000 VND as 5,000 | [0019](docs/adr/0019-two-way-event-compatibility.md), [0020](docs/adr/0020-producers-write-with-their-own-schema.md) |
| How is a bad release rolled back? | Only the pods go back. Every migration must work with the previous version of the code, so the database stays | [0021](docs/adr/0021-stateless-services-on-kubernetes.md) |
| What about vulnerable libraries? | CI scans the libraries inside each jar when they change, and every week. A finding is patched, or accepted in writing with a reason and an expiry date | [0024](docs/adr/0024-patch-within-boot-3-5-and-gate-known-vulnerabilities.md) |
| Where did the time go? | Each event stores its trace id in the outbox, so a premium is one trace across both services, including the time it waited. If the trace receiver is down, money still moves | [0025](docs/adr/0025-trace-transactions-across-services.md) |

All [25 decision records](docs/adr/README.md) and the other design documents are in Vietnamese.

## What this is not

- **Not connected to a real bank.** The bank is simulated, and all data is [fictional](mock-data/README.md). A real bank must be able to say whether it received a debit, and must refuse an expired one. Otherwise a person settles those payments ([0012](docs/adr/0012-payment-reconciliation.md)).
- **Not fully automatic.** Refunds are made by hand, and a person decides when to retry a rejected payout, for now through the API. Paying into another account is done outside the system. Alerts show on a dashboard but are not sent to anyone.
- **Not sized for production.** One Kafka broker, one Kubernetes node, one Gateway, no TLS. Failures were tested; throughput was not.
- **Not a measure of AI accuracy.** On 12 sample claims the decisions and amounts matched, and the fraud score in 8, but [that run](docs/evals/2026-12-claim-audit-week8.md) skipped the photo; [six](docs/evals/2026-12-claim-demo-week10.md) also ran from photo to decision. Real photos may score lower.
- **Not fast without a GPU.** The local model needs about 10 minutes to read one invoice on a laptop.
- **Not complete.** Issuing policies, creating their premium schedules and cross-selling have no code yet.

## Run it

| To | Run | Needs |
| --- | --- | --- |
| See the money flows proven end to end | `make e2e` (about 8 minutes, AI Service is a stub) | Docker, Java 21, Maven |
| Kill pods while premiums are collected | [Kubernetes guide](infra/k8s/README.md#run-it) | Docker (5.5 GB of free memory), k3d, kubectl, Make, Python |
| Submit and review a claim in the browser | [Claim demo runbook](docs/demo/README.md) | Docker, Java 21, Maven, uv, and Ollama or a Gemini key |
| Develop a service | [Local setup](infra/README.md#run-locally) | Docker, Java 21, Maven, uv |

## Repository

No service reads another one's database. In the Java services, an ArchUnit test fails the build if domain code imports a framework.

| Path | Content |
| --- | --- |
| [`services/payment-service`](services/payment-service/README.md) | Debits, payouts, reconciliation with the bank |
| [`services/policy-service`](services/policy-service/README.md) | Due premiums, retries, policies that lapse when unpaid, claim decisions |
| [`services/api-gateway`](services/api-gateway/README.md) | Login (tokens never reach the browser), rate limits, claim page |
| [`services/ai-intelligent-service`](services/ai-intelligent-service/README.md) | Invoice reading, clause retrieval, fraud score, evaluation results |
| [`contracts`](contracts/README.md) | Event and API contracts: the only thing Java and Python share |
| [`tests/e2e`](tests/e2e/README.md) | The real Java services, two processes each, on real Kafka, PostgreSQL and Redis |
| [`infra`](infra/README.md) | Docker Compose, Kubernetes, [monitoring with screenshots](infra/observability/README.md) |
| [`docs`](docs/) | [Architecture](docs/architecture.md), [database schema](docs/database-schema.md), test reports |
