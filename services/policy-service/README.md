# Policy Service

Java 21 + Spring Boot 3 + Maven. Owns policies, premium schedules and claim limits. It drives premium collection through events (it tells Payment Service which installment to collect and reacts to the result), and it makes the final money decision on claims: AI proposes an amount, Policy caps it by the remaining annual limit and publishes `ClaimApproved` for Payment to pay out.

```bash
mvn -B test                                              # unit + ArchUnit, no Docker needed
mvn -B verify                                            # + Testcontainers integration tests (needs Docker)
mvn spring-boot:run -Dspring-boot.run.profiles=local     # needs `make infra-up`
```

## Features

| Feature | Entry point | ADR |
| --- | --- | --- |
| Publish `PremiumDue` for due installments; several pods share the work with `FOR UPDATE SKIP LOCKED` | `DuePremiumJob` → `ScanDuePremiumsService` | [0005](../../docs/adr/0005-transactional-outbox-inbox.md) |
| Event publishing (JSON outbox → Avro) | `OutboxRelay` | [0005](../../docs/adr/0005-transactional-outbox-inbox.md) |
| Apply `PaymentSucceeded` / `PaymentFailed`: installment `PAID` / `OVERDUE`, retry scheduling, `ACTIVE ⇄ GRACE` | `PaymentResultConsumer` → `RecordPaymentResultService` | [0011](../../docs/adr/0011-kafka-error-handling-and-relay.md), [0014](../../docs/adr/0014-premium-retry-grace-and-lapse.md) |
| Lapse policies whose oldest unpaid installment is past the grace period | `PolicyLapseJob` → `LapseOverduePoliciesService` | [0014](../../docs/adr/0014-premium-retry-grace-and-lapse.md) |
| Claim approval: `approvedAmount = min(AI proposal, remaining annual limit)`, limit deduction, claim record and `ClaimApproved` outbox event in one transaction locked per policy | `POST /v1/claims/{claimId}/approval` → `ApproveClaimService` | [0006](../../docs/adr/0006-idempotency-and-locking.md), [0010](../../docs/adr/0010-deterministic-fraud-score.md) |

Design points:

- Every decision about one policy (payment result, lapse, claim approval) locks the policy row first, so a policy that has just been paid can never be lapsed, and two claims approved at the same moment can never spend the same limit twice. A 50-thread test approves two claims (15M and 6M VND) against 8M of remaining limit and always pays out exactly 8M; a `CHECK (used_amount <= limit_amount)` is the last safety net.
- Claim approval is idempotent: the same `Idempotency-Key` returns the stored decision (`Idempotent-Replayed: true`), and a claim id is decided only once (unique constraint). Who may approve depends on the fraud score: a service account (`claims:approve:auto`) only below 30, a human reviewer (`claims:approve`) below 60, nobody from 60 (sent to the fraud unit). The approver comes from the JWT and the payout account from the policy, never from the request body.
- Status change and outbox event are written in the same transaction; inbox and business change are written in the same transaction.
- Money that moved without a matching obligation (cancelled installment, inactive policy, installment already paid by another payment) is always recorded and flagged through `policy.payment.results`, never silently dropped.
- Events that do not match Policy data go to `<topic>.DLT` instead of being retried forever.

Not yet implemented: policy issuance, schedule generation, the query endpoints in `contracts/openapi/policy.yaml` (including `remaining-limit`), and the payout on the Payment side (next PR).

## Where things are

| Item | Location |
| --- | --- |
| Migrations | `src/main/resources/db/migration` V1-V5. The next migration is **V6** |
| Avro classes | generated from `../../contracts/events` into `target/generated-sources/avro` |
| Architecture rules | `src/test/java/.../architecture/ArchitectureTest.java` |

Packages follow Payment Service (hexagonal), plus `adapter.in.scheduler` for the two jobs. Annual limits per product benefit live in `policy.product_benefit_limit` (loaded by `mock-data/seed/policy_seed.sql`); a benefit with no row cannot be approved.
