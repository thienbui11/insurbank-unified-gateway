# Contracts

Single source of truth for communication between services. Java and Python share **no** code, only this folder.

## events/ (Avro)

| File | Topic | Producer | Consumers | Key |
| --- | --- | --- | --- | --- |
| `PremiumDue.avsc` | `insurbank.policy.premium-due.v1` | Policy | Payment | `policyId` |
| `PaymentSucceeded.avsc` | `insurbank.payment.succeeded.v1` | Payment | Policy, AI | `policyId` |
| `PaymentFailed.avsc` | `insurbank.payment.failed.v1` | Payment | Policy | `policyId` |
| `ClaimApproved.avsc` | `insurbank.claim.approved.v1` | Policy | Payment | `policyId` |

Rules (ADR-0004):

1. **BACKWARD** compatibility: new fields must have a `default`; required fields are never renamed or removed.
2. Breaking change → a new schema in the `v2` namespace and a new `.v2` topic, running side by side during the migration.
3. Money: `decimal(19,2)`. Timestamps: `timestamp-millis` in UTC. Dates: `date`. Ids: `uuid`.
4. Code-list values (`channel`, `failureCode`, `decision`) are `string` rather than Avro `enum`, so adding a value does not break older consumers.
5. Metadata travels in Kafka headers: `event_id`, `event_type`, `traceparent`, `correlation_id`.

Code generation:

- Java: `avro-maven-plugin` in the `pom.xml` of payment-service and policy-service reads `../../contracts/events`.
- Python: the `.avsc` files are used directly with `confluent_kafka.schema_registry.avro.AvroDeserializer`.

Registration ([ADR-0020](../docs/adr/0020-producers-write-with-their-own-schema.md)): each service writes with the schema it was built with, so a newer version in the registry never changes what a running pod sends. The `.avsc` files of a release must be registered for each topic and its `.DLT` before that release starts, and older versions must stay registered for rollbacks. Editing only a `doc` also creates a new version. The `local` profile registers contracts by itself.

## openapi/

| File | Service | Notes |
| --- | --- | --- |
| `payment.yaml` | Payment | `POST /v1/payments` (requires the `Idempotency-Key` header) and `GET /v1/payments/{paymentId}`; transaction summary for cross-sell is still a skeleton |
| `policy.yaml` | Policy | Policy and premium schedule lookup |
| `ai-service.yaml` | AI | OCR, claim assessment, cross-sell |

`payment.yaml` documents the implemented payment endpoints in full; the remaining endpoints and specs are still skeletons and gain detail as each use case is built. Errors always follow RFC 9457 `application/problem+json`.
