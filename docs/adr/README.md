# Architecture Decision Records

Every architectural decision with long-term impact is recorded as a short ADR based on [0000-template.md](0000-template.md). An `Accepted` ADR is never edited; to change a decision, write a new ADR with status `Supersedes ADR-xxxx`. ADR bodies are written in Vietnamese.

| ADR | Title | Status | Date |
| --- | --- | --- | --- |
| [0001](0001-monorepo-polyglot-microservices.md) | Monorepo for polyglot microservices | Accepted | 2026-12-01 |
| [0002](0002-maven-build.md) | Maven as the Java build tool | Accepted | 2026-12-01 |
| [0003](0003-split-payment-policy-database-per-service.md) | Separate Payment and Policy services, one database each | Accepted | 2026-12-01 |
| [0004](0004-avro-schema-registry.md) | Avro + Confluent Schema Registry for events | Accepted; compatibility level superseded by ADR-0019 | 2026-12-01 |
| [0005](0005-transactional-outbox-inbox.md) | Transactional outbox + inbox | Accepted | 2026-12-01 |
| [0006](0006-idempotency-and-locking.md) | Idempotency-Key, partial unique index and Redis lock | Accepted | 2026-12-01 |
| [0007](0007-auto-debit-two-short-transactions.md) | Auto-debit with two short transactions | Accepted | 2026-12-01 |
| [0008](0008-data-conventions.md) | PostgreSQL data conventions (G1 to G7) | Accepted | 2026-12-01 |
| [0009](0009-vision-llm-gemini-ollama.md) | Vision LLM: Gemini Flash with Ollama + Qwen2.5-VL as fallback | Superseded by ADR-0016 | 2026-12-01 |
| [0010](0010-deterministic-fraud-score.md) | Deterministic Fraud Score; the LLM contributes at most 10 points | Accepted | 2026-12-01 |
| [0011](0011-kafka-error-handling-and-relay.md) | Inbox in TX1, consumer retry/DLT, OutboxRelay error classification | Accepted | 2026-12-01 |
| [0012](0012-payment-reconciliation.md) | Reconcile stuck payments by bank inquiry; debit instructions expire | Accepted | 2026-12-01 |
| [0013](0013-manual-api-recollects-failed-installments.md) | MANUAL_API only re-collects failed installments, using data from the previous attempt | Accepted | 2026-12-04 |
| [0014](0014-premium-retry-grace-and-lapse.md) | Premium retry, grace period and policy lapse | Accepted | 2026-12-05 |
| [0015](0015-synthetic-ocr-evaluation.md) | Evaluate invoice OCR on a synthetic dataset whose ground truth is known by construction | Accepted | 2026-12-06 |
| [0016](0016-vision-ocr-fallback-and-async.md) | Vision OCR: Gemini primary, Qwen3-VL fallback on availability only, asynchronous jobs | Supersedes ADR-0009 | 2026-12-10 |
| [0017](0017-one-payout-per-invoice.md) | One payout per invoice, enforced by a unique index in Policy | Accepted | 2026-12-22 |
| [0018](0018-tested-alert-rules-and-committed-lag.md) | Alert rules are tested files in the repo; consumer lag comes from committed offsets | Accepted | 2026-12-24 |
| [0019](0019-two-way-event-compatibility.md) | Event contracts must be compatible in both directions, more strictly than the registry's FULL level | Supersedes ADR-0004 (compatibility level only) | 2026-12-25 |
| [0020](0020-producers-write-with-their-own-schema.md) | Producers write events with the schema they were built with, not the latest registered one | Accepted; amends ADR-0004, closes the open point of ADR-0019 | 2026-12-25 |
| [0021](0021-stateless-services-on-kubernetes.md) | Only the four stateless services run on Kubernetes; every deployment registers schemas, migrates, then replaces pods | Accepted | 2026-12-25 |
| [0022](0022-submitter-never-decides-own-claim.md) | The person who submits a claim never decides it, and reviewers cannot approve claims they describe themselves | Accepted | 2026-12-29 |
| [0023](0023-retry-failed-claim-payouts.md) | A failed claim payout is retried as a new instruction; each claim has at most one payout that has not failed | Accepted; amends ADR-0006 (one endpoint without `Idempotency-Key`) | 2026-12-29 |
| [0024](0024-patch-within-boot-3-5-and-gate-known-vulnerabilities.md) | Patch within Spring Boot 3.5; CI blocks known vulnerabilities nobody has reviewed | Accepted | 2026-12-29 |
| [0025](0025-trace-transactions-across-services.md) | One transaction is one trace; the trace id is stored next to work handed over through the database | Accepted | 2027-01-01 |
