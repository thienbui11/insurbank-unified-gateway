# Payment Service

Java 21 + Spring Boot 3 + Maven. Automatic premium collection (auto-debit) with **idempotency**, **Redis lock**, **outbox + Kafka (Avro)**, reconciliation of stuck payments, and claim payouts (exactly one bank credit per approved claim).

```bash
mvn -B test                                              # unit + ArchUnit, no Docker needed
mvn -B verify                                            # + Testcontainers integration tests (needs Docker)
mvn spring-boot:run -Dspring-boot.run.profiles=local     # needs `make infra-up`
```

## Problems it solves

| Problem | Solution | ADR |
| --- | --- | --- |
| Double charge on retry or concurrency | Three layers: Redis lock per policy (fail-closed), `Idempotency-Key`, and a partial unique index allowing one active payment per installment. A 50-thread test proves exactly one debit | [0006](../../docs/adr/0006-idempotency-and-locking.md) |
| Calling the bank inside a DB transaction | Two short transactions around the bank call; a timeout becomes `UNKNOWN` and is never retried automatically | [0007](../../docs/adr/0007-auto-debit-two-short-transactions.md) |
| Lost or duplicated events | Transactional outbox with a relay, inbox (`processed_event`) on the consumer side, retry + DLT | [0005](../../docs/adr/0005-transactional-outbox-inbox.md), [0011](../../docs/adr/0011-kafka-error-handling-and-relay.md) |
| Payments stuck in `UNKNOWN` / `PROCESSING` | Reconciliation job that only inquires the bank and never re-debits; debit instructions expire after 2 minutes | [0012](../../docs/adr/0012-payment-reconciliation.md) |
| Failures nobody notices | Alert rules unit-tested with data from a real incident; consumer lag from committed offsets, so a message retried forever is visible; one runbook section per alert; money charged without a matching premium raises an alert | [0018](../../docs/adr/0018-tested-alert-rules-and-committed-lag.md) |
| Manual collection without trusting client data | `POST /v1/payments` only re-collects a failed installment, using the account and amount of that failed payment | [0013](../../docs/adr/0013-manual-api-recollects-failed-installments.md) |

## Features

| Feature | Entry point | ADR |
| --- | --- | --- |
| Auto-debit on `PremiumDue` | `PremiumDueConsumer` → `ExecuteAutoDebitService` | [0006](../../docs/adr/0006-idempotency-and-locking.md), [0007](../../docs/adr/0007-auto-debit-two-short-transactions.md), [0011](../../docs/adr/0011-kafka-error-handling-and-relay.md) |
| Manual re-collection of a failed installment | `POST /v1/payments` → `CreateManualPaymentService` | [0013](../../docs/adr/0013-manual-api-recollects-failed-installments.md) |
| Payment lookup | `GET /v1/payments/{paymentId}` | |
| Event publishing | `OutboxRelay` (Avro, Schema Registry; writes with the schema it was built with) | [0005](../../docs/adr/0005-transactional-outbox-inbox.md), [0020](../../docs/adr/0020-producers-write-with-their-own-schema.md) |
| Reconciliation of `UNKNOWN` / stuck `PROCESSING` | `PaymentReconciliationJob` → `ReconcilePaymentsService`, `ReconcileDisbursementsService` | [0012](../../docs/adr/0012-payment-reconciliation.md) |
| Retention of outbox, inbox and idempotency keys | `HousekeepingJob` | |
| Claim payout on `ClaimApproved` | `ClaimApprovedConsumer` → `ExecuteDisbursementService` | [0006](../../docs/adr/0006-idempotency-and-locking.md), [0007](../../docs/adr/0007-auto-debit-two-short-transactions.md) |
| Retry of a failed claim payout | `POST /v1/disbursements/{disbursementId}/retry` → `RetryDisbursementService` | [0023](../../docs/adr/0023-retry-failed-claim-payouts.md) |
| Account behaviour features for claim assessment (aggregates only, never raw transactions) | `GET /v1/accounts/{accountRef}/behavior-features` → `GetBehaviorFeaturesService` | [0010](../../docs/adr/0010-deterministic-fraud-score.md) |
| Every payout attempt of a claim, newest first, for the claims web page | `GET /v1/disbursements?claimId=` → `GetDisbursementService` | |

### Access

Every endpoint checks the JWT itself, even behind the Gateway. Each group of endpoints needs its own scope, and Keycloak only grants a scope through a role:

| Endpoints | Scope | Who has it |
| --- | --- | --- |
| `POST /v1/payments`, `GET /v1/payments/{paymentId}` | `payments:collect` | Users with the `payments-collector` role. Claims officers and reviewers do not have it, so logging in to the claims page does not let anyone debit a customer. No demo user has this role |
| `GET /v1/accounts/{accountRef}/behavior-features` | `accounts:behavior:read` | The `policy-service` client only (client credentials) |
| `GET /v1/disbursements` | `claims:submit` or `claims:approve` | Claims officers and reviewers |
| `POST /v1/disbursements/{disbursementId}/retry` | `claims:approve` | Reviewers |

A request rejected for a missing scope (`403`) never reaches the use case: nothing is debited and no idempotency key is stored.

### Bank call metrics

`MeteredCoreBank` wraps the bank adapter and records the timer `payment.bank.calls{operation, outcome}` (`debit`, `credit`, `inquire`, `inquire_credit`), so a real bank adapter is measured without changing it. It returns the bank's answer and rethrows the bank's exception untouched, and it swallows its own recording errors: the use case treats any exception as "we do not know whether the money moved", so a metrics failure after a successful debit would otherwise turn a collected premium into `UNKNOWN`.

### Tracing

A premium is one trace across both services ([ADR-0025](../../docs/adr/0025-trace-transactions-across-services.md)). The outbox stores the trace id with the event, and the relay continues it, so the trace also shows how long the event waited. Inside a trace, each bank call is a span written after the bank has answered. Tags go through an allowlist: no account reference, amount or error message leaves the service. Off by default; [how to turn it on](../../infra/README.md#follow-one-transaction). `AutoDebitWithDeadTraceReceiverIT` delivers one event 50 times at once while the trace receiver is down: the customer is debited once. `ConsumerTracingIT` breaks the tracing library inside the consumer: the premium is still collected, and the next event is not blocked.

### Scheduled jobs

Every `@Scheduled` job has its own platform thread, so reconciliation waiting for a slow bank never delays the outbox relay. Spring Boot's default scheduler with virtual threads runs all fixed-delay jobs on a single thread; `SlowJobIsolationIT` reproduces that stall and `SchedulerPoolSizeTest` fails when a job is added without a thread for it.

### Claim payout (week 9)

- Same two-short-transactions pattern as auto-debit: TX1 records the inbox row and the `disbursement` (`PENDING → PROCESSING`), the bank credit runs outside any transaction with `external_ref = disbursement.id`, TX2 stores `SUCCEEDED`, `FAILED` or `UNKNOWN`.
- A timeout leaves the payout `UNKNOWN` and it is never sent again. The reconciliation job settles `UNKNOWN` and stuck `PROCESSING` payouts by asking the bank (`inquireCredit`), never by sending the credit again. "The bank has no such instruction" becomes `FAILED` (`BANK_NOT_RECEIVED`) only after the instruction's expiry plus a grace period, because until then the instruction may still be on its way. Many pods can reconcile at once: an optimistic lock on `version` lets exactly one of them settle each payout, so no Redis lock is needed.
- Metrics: `payment.reconciliation.disbursements{outcome}` per run and the gauge `payment.disbursement.awaiting.reconciliation.oldest.age` (seconds). A gauge that keeps growing means a customer is still waiting for a payout and someone needs to look.
- Three layers stop a double payout: the inbox (same message delivered twice), the unique indexes (another event for the same claim, or a second live payout), and a bank that is idempotent on `external_ref`. There is no Redis lock: a credit has no hot balance row to protect on the Payment side.
- Payment pays exactly the `approvedAmount` Policy decided and does not recompute it. As a second line of defence it rejects events that should never be paid (decision other than `APPROVE`/`PARTIAL`, Fraud Score of 60 or more) and sends them to the DLT.
- No result event yet: the contracts do not have `ClaimPaid`.

### Retrying a failed payout

- When the bank rejects a payout (blocked account, for example), the claim stays approved and the customer has no money. A reviewer retries it with `POST /v1/disbursements/{disbursementId}/retry`. The request has no body: amount and account are copied from the failed payout, so nobody can change where the money goes.
- **A retry is a new row with a new id.** The id is the bank's instruction reference, and the bank answers a repeated reference with its old rejection. The failed row is never changed.
- **Only `FAILED` can be retried**, because that is the only state in which the money certainly did not move. `UNKNOWN` and `PROCESSING` answer `409` and wait for reconciliation.
- **Two unique indexes keep it to one payment.** The key `retry:{failed id}` gives everyone who presses the button the same payout (`RetryDisbursementIT`: 50 threads, one credit). `uq_disbursement_active_per_claim` allows one payout per claim that has not failed, whatever code or SQL inserts it. With both removed, the same test pays 50 times.
- There is no `Idempotency-Key` header here: the failed payout's id is already the key, and it also covers two different people, which a key made by each client would not.
- The gauge `payment.disbursement.failed.unresolved` counts failed payouts nobody has handled. The alert `ClaimPayoutFailed` stays on until that is zero. Some accounts can never be paid; for those the [runbook](../../docs/runbook-alerts.md) has the SQL that records a manual payment **before** the money is sent, which also blocks the retry. `ManualPayoutRunbookIT` runs that SQL straight from the runbook.

### Data for claim assessment (week 10)

- Policy Service asks for three features of the policy's debit account before AI assesses a claim: account age in days, number of salary credits in the last 3 months, and whether a third-party transfer arrived in the 7 days before a premium debit. They feed the AI fraud rule `BEHAVIOR_ANOMALY`. Only these aggregates leave Payment; the ledger itself never does.
- The 3-month window and the dates are computed in Vietnam business time, not UTC, so a transfer booked at 23:30 local time counts on the right day. An account with no opening date returns `accountAgeDays: null` (no signal) instead of a guess.
- In this portfolio the features are read from the mock core bank (`MockAccountActivityAdapter`, `local`/`test` profiles); a real deployment would implement `AccountActivityPort` against the bank's data.

## Where things are

| Item | Location |
| --- | --- |
| Migrations | `src/main/resources/db/migration` (V1-V4, V6-V8, V11), `db/migration-local` (V5 mock core bank, V9 mock bank credits, V10 account opening date, `local`/`test` profiles only). The next production migration is **V12** |
| Avro classes | generated from `../../contracts/events` into `target/generated-sources/avro` |
| Architecture rules | `src/test/java/.../architecture/ArchitectureTest.java` |
| HTTP contract | [`contracts/openapi/payment.yaml`](../../contracts/openapi/payment.yaml) |

Packages (hexagonal): `domain` → `application` (port.in, port.out, command, service) → `adapter` (in.web, in.messaging, in.scheduling, out.persistence, out.bank, out.ai) + `infrastructure` (id, idempotency, inbox, lock, outbox, messaging, error, security, observability, housekeeping) + `config`. Each package is described in its `package-info.java`.

> Build note: `kafka-avro-serializer` is downloaded from `https://packages.confluent.io/maven/`; if your network blocks this host, mirror it through Nexus/Artifactory.
