# Policy Service

Java 21 + Spring Boot 3 + Maven. Owns policies and premium schedules, and drives premium collection through events: it tells Payment Service which installment to collect and reacts to the result.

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

Design points:

- Every decision about one policy (payment result, lapse) locks the policy row first, so a policy that has just been paid can never be lapsed.
- Status change and outbox event are written in the same transaction; inbox and business change are written in the same transaction.
- Money that moved without a matching obligation (cancelled installment, inactive policy, installment already paid by another payment) is always recorded and flagged through `policy.payment.results`, never silently dropped.
- Events that do not match Policy data go to `<topic>.DLT` instead of being retried forever.

Not yet implemented: policy issuance, schedule generation, the query API in `contracts/openapi/policy.yaml`, and claim approval (week 6).

## Where things are

| Item | Location |
| --- | --- |
| Migrations | `src/main/resources/db/migration` V1-V4. The next migration is **V5** |
| Avro classes | generated from `../../contracts/events` into `target/generated-sources/avro` |
| Architecture rules | `src/test/java/.../architecture/ArchitectureTest.java` |

Packages follow Payment Service (hexagonal), plus `adapter.in.scheduler` for the two jobs.
