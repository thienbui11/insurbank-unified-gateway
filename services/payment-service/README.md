# Payment Service

Java 21 + Spring Boot 3 + Maven. Automatic premium collection (auto-debit) with **idempotency**, **Redis lock**, **outbox + Kafka (Avro)**, reconciliation of stuck payments, and a 3-month transaction history summary for cross-sell.

```bash
mvn -B test                                              # unit + ArchUnit, no Docker needed
mvn -B verify                                            # + Testcontainers integration tests (needs Docker)
mvn spring-boot:run -Dspring-boot.run.profiles=local     # needs `make infra-up`
```

## Features

| Feature | Entry point | ADR |
| --- | --- | --- |
| Auto-debit on `PremiumDue` | `PremiumDueConsumer` → `ExecuteAutoDebitService` | [0006](../../docs/adr/0006-idempotency-and-locking.md), [0007](../../docs/adr/0007-auto-debit-two-short-transactions.md), [0011](../../docs/adr/0011-kafka-error-handling-and-relay.md) |
| Manual re-collection of a failed installment | `POST /v1/payments` → `CreateManualPaymentService` | [0013](../../docs/adr/0013-manual-api-recollects-failed-installments.md) |
| Payment lookup | `GET /v1/payments/{paymentId}` | |
| Event publishing | `OutboxRelay` (Avro, Schema Registry) | [0005](../../docs/adr/0005-transactional-outbox-inbox.md) |
| Reconciliation of `UNKNOWN` / stuck `PROCESSING` | `PaymentReconciliationJob` → `ReconcilePaymentsService` | [0012](../../docs/adr/0012-payment-reconciliation.md) |
| Retention of outbox, inbox and idempotency keys | `HousekeepingJob` | |

## Where things are

| Item | Location |
| --- | --- |
| Migrations | `src/main/resources/db/migration` (V1-V4, V6-V7), `db/migration-local` (V5 mock core bank, `local`/`test` profiles only). The next production migration is **V8** |
| Avro classes | generated from `../../contracts/events` into `target/generated-sources/avro` |
| Architecture rules | `src/test/java/.../architecture/ArchitectureTest.java` |
| HTTP contract | [`contracts/openapi/payment.yaml`](../../contracts/openapi/payment.yaml) |

Packages (hexagonal): `domain` → `application` (port.in, port.out, command, service) → `adapter` (in.web, in.messaging, in.scheduling, out.persistence, out.bank, out.ai) + `infrastructure` (id, idempotency, inbox, lock, outbox, messaging, error, security, observability, housekeeping) + `config`. Each package is described in its `package-info.java`.

> Build note: `kafka-avro-serializer` is downloaded from `https://packages.confluent.io/maven/`; if your network blocks this host, mirror it through Nexus/Artifactory.
