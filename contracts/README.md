# Contracts

Single source of truth for communication between services. Java and Python share **no** code, only this folder.

## events/ (Avro)

| File | Topic | Producer | Consumers | Key |
| --- | --- | --- | --- | --- |
| `PremiumDue.avsc` | `insurbank.policy.premium-due.v1` | Policy | Payment | `policyId` |
| `PaymentSucceeded.avsc` | `insurbank.payment.succeeded.v1` | Payment | Policy, AI | `policyId` |
| `PaymentFailed.avsc` | `insurbank.payment.failed.v1` | Payment | Policy | `policyId` |
| `ClaimApproved.avsc` | `insurbank.claim.approved.v1` | Policy | Payment | `policyId` |

Rules (ADR-0004, ADR-0019):

1. **Two-way** compatibility: the version on `main` and the new version must be able to read each other's messages, because Payment and Policy both produce and consume, and old and new pods run side by side during a rolling deploy.

   | Allowed | Blocked |
   | --- | --- |
   | Add a field that has a `default` | Add a field without a `default` |
   | Remove a field that has a `default` | Remove or rename a required field |
   | Reorder fields, edit `doc` | Change the type of a field, including `logicalType`, `precision` and `scale` |
   | Add a new contract | Drop a `default`, rename the record, change its namespace, delete a contract |

2. Breaking change → a new schema in the `com.insurbank.events.v2` namespace and a new `.v2` topic, running side by side during the migration. Once nobody uses the old topic, delete its `.avsc` and add the file name to `RETIRED` in `check.py` in the same PR.
3. Money: `decimal(19,2)`. Timestamps: `timestamp-millis` in UTC. Dates: `date`. Ids: `uuid`.
4. Code-list values (`channel`, `failureCode`, `decision`) are `string` rather than Avro `enum`, so adding a value does not break older consumers.
5. Metadata travels in Kafka headers: `event_id`, `event_type`, `traceparent`, `correlation_id`.

`make contracts-test` compares the working tree with `origin/main` and needs no Docker. CI runs it on every pull request that touches this folder, and the Claude Code hook applies the same rules to every contract it edits. It is stricter than the Schema Registry on purpose: at level `FULL` the registry still accepts a money field going from `decimal(19,2)` to `decimal(19,0)`, after which an old consumer reads 500,000 VND as 5,000.

Code generation:

- Java: `avro-maven-plugin` in the `pom.xml` of payment-service and policy-service reads `../../contracts/events`.
- Python: the `.avsc` files are used directly with `confluent_kafka.schema_registry.avro.AvroDeserializer`.

## openapi/

| File | Service | Notes |
| --- | --- | --- |
| `payment.yaml` | Payment | `POST /v1/payments` (requires the `Idempotency-Key` header) and `GET /v1/payments/{paymentId}`; transaction summary for cross-sell is still a skeleton |
| `policy.yaml` | Policy | Policy and premium schedule lookup |
| `ai-service.yaml` | AI | OCR, claim assessment, cross-sell |

`payment.yaml` documents the implemented payment endpoints in full; the remaining endpoints and specs are still skeletons and gain detail as each use case is built. Errors always follow RFC 9457 `application/problem+json`.
