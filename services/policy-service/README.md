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
| Event publishing (JSON outbox → Avro, written with the schema it was built with) | `OutboxRelay` | [0005](../../docs/adr/0005-transactional-outbox-inbox.md), [0020](../../docs/adr/0020-producers-write-with-their-own-schema.md) |
| Apply `PaymentSucceeded` / `PaymentFailed`: installment `PAID` / `OVERDUE`, retry scheduling, `ACTIVE ⇄ GRACE` | `PaymentResultConsumer` → `RecordPaymentResultService` | [0011](../../docs/adr/0011-kafka-error-handling-and-relay.md), [0014](../../docs/adr/0014-premium-retry-grace-and-lapse.md) |
| Lapse policies whose oldest unpaid installment is past the grace period | `PolicyLapseJob` → `LapseOverduePoliciesService` | [0014](../../docs/adr/0014-premium-retry-grace-and-lapse.md) |
| Claim approval: `approvedAmount = min(AI proposal, remaining annual limit)`, limit deduction, claim record and `ClaimApproved` outbox event in one transaction locked per policy | `POST /v1/claims/{claimId}/approval` → `ApproveClaimService` | [0006](../../docs/adr/0006-idempotency-and-locking.md), [0010](../../docs/adr/0010-deterministic-fraud-score.md) |
| Claim submission from the web: upload an invoice image, Policy checks the policy, sends the image to AI Service for OCR and stores the submission | `POST /v1/claims` → `SubmitClaimService` | [0016](../../docs/adr/0016-vision-ocr-fallback-and-async.md) |
| Background pipeline: OCR → AI assessment (with bank behaviour features from Payment) → auto-approval or human review, on every pod | `ClaimSubmissionJob` → `ProcessClaimSubmissionsService` | [0007](../../docs/adr/0007-auto-debit-two-short-transactions.md), [0010](../../docs/adr/0010-deterministic-fraud-score.md) |
| Reviewer decision on a held claim (lower the amount, never above the covered amount; fraud score ≥ 60 cannot be approved; never by the person who submitted it) | `POST /v1/claims/{claimId}/review` → `ReviewClaimService` | [0006](../../docs/adr/0006-idempotency-and-locking.md), [0022](../../docs/adr/0022-submitter-never-decides-own-claim.md) |
| One payout per invoice: an invoice fingerprint (hash of seller tax code, symbol and number) with a partial unique index over approved claims; a duplicate gets `422 DUPLICATE_INVOICE` on every approval path | `ClaimDecisionCore`, `InvoiceFingerprint` | [0017](../../docs/adr/0017-one-payout-per-invoice.md) |
| Review queue: claims waiting for a reviewer, oldest first, the caller's own submissions last and not counted as theirs to decide. Up to 50 rows without the AI report; only `claims:approve` can read it | `GET /v1/claims?status=AWAITING_REVIEW` | [0022](../../docs/adr/0022-submitter-never-decides-own-claim.md) |
| Submission view (status, invoice check, AI report, money decision) and OCR result proxied from AI Service | `GET /v1/claims/{claimId}`, `GET /v1/claims/{claimId}/ocr` | |

Design points:

- Every decision about one policy (payment result, lapse, claim approval) locks the policy row first, so a policy that has just been paid can never be lapsed, and two claims approved at the same moment can never spend the same limit twice. A 50-thread test approves two claims (15M and 6M VND) against 8M of remaining limit and always pays out exactly 8M; a `CHECK (used_amount <= limit_amount)` is the last safety net.
- Claim approval is idempotent: the same `Idempotency-Key` returns the stored decision (`Idempotent-Replayed: true`), and a claim id is decided only once (unique constraint). Who may approve depends on the fraud score: a service account (`claims:approve:auto`, the only caller `/approval` accepts) below 30, a human reviewer (`claims:approve`, through `/review`) below 60, nobody from 60 (sent to the fraud unit). The approver comes from the JWT and the payout account from the policy, never from the request body.
- An invoice is paid at most once, even when it is submitted to two policies at the same time on two pods. The policy row lock cannot help there (two policies are two different rows), so the guard is a unique index on the invoice itself: `INSERT ... ON CONFLICT DO NOTHING` runs before the limit is deducted, and the loser gets zero rows with nothing to roll back. A 50-thread test over two policies always ends with one approved claim and one `ClaimApproved`. Only the hash is stored, because the tax code of a household business is its owner's personal ID number.
- A claim that needs a reviewer needs two accounts. A reviewer who submitted a claim gets `403 CLAIM_SELF_REVIEW` on it, for approval and rejection alike, whatever roles the account has, and `/approval` refuses people. Two `CHECK` constraints repeat the rule, so an old pod still running during a rollout, or after a rollback, cannot pay such a claim either.
- Status change and outbox event are written in the same transaction; inbox and business change are written in the same transaction.
- A premium is one trace from `PremiumDue` to the recorded result, because the outbox stores the trace id with the event ([ADR-0025](../../docs/adr/0025-trace-transactions-across-services.md)). Scheduled scans that find nothing start no trace. Off by default; [how to turn it on](../../infra/README.md#follow-one-transaction).
- Money that moved without a matching obligation (cancelled installment, inactive policy, installment already paid by another payment) is always recorded and raises the `PaymentNeedsAttention` alert, never silently dropped.
- Events that do not match Policy data go to `<topic>.DLT` instead of being retried forever.
- Every `@Scheduled` job has its own platform thread, so a claim waiting for AI (up to 120 s) never delays the outbox relay or the due-premium scan. Spring Boot's default scheduler with virtual threads runs all fixed-delay jobs on a single thread; `SlowJobIsolationIT` reproduces that stall and `SchedulerPoolSizeTest` fails when a job is added without a thread for it.

Claim submission (week 10, [design](../../docs/plans/2026-12-21-claim-submission-week10-design.md)):

- No call to AI or Payment happens inside a database transaction. The job leases one submission with `FOR UPDATE SKIP LOCKED` plus a lease token, calls the other services, then writes the result only if it still holds the lease (`WHERE lease_token = ?`). A pod that dies mid-way just lets the lease expire; a test runs 5 "pods" over 10 submissions and each one is assessed and paid exactly once.
- Saving the AI report and approving the payout happen in the **same transaction**, so a crash can never leave a submission "assessed but never decided". The assessment call is idempotent on AI's side (key derived from the inputs), so a retry gets the stored report back instead of a second LLM run.
- Auto-approval requires all of: AI proposes APPROVE/PARTIAL, fraud score < 30, a positive proposed amount with cited clauses, bank behaviour features actually returned by Payment, and an invoice that AI found in the e-invoice registry (`VERIFIED`). Missing bank data or an unverified invoice never counts as "clean": the claim waits for a reviewer.
- Policy calls AI and Payment with its own OAuth2 client-credentials token (cached), with per-endpoint timeouts and Resilience4j circuit breakers. OCR and assessment have separate breakers, so an assessment that runs for up to 2 minutes cannot use up the half-open trial calls and block new submissions while AI recovers. Transient failures back off 10 s → 30 s → 2 min → 10 min and stop after 8 attempts (`FAILED`, `AI_UNAVAILABLE`).
- Policy stores neither the image nor the OCR JSON (it contains the buyer's name and address); the web page reads OCR through the proxy endpoint, which answers `410` with `OCR_RESULT_PURGED` once AI has purged it, or `OCR_RESULT_NOT_FOUND` when AI does not know the job.

Not yet implemented: policy issuance, schedule generation, and the policy query endpoints in `contracts/openapi/policy.yaml` (including `remaining-limit`). The payout itself is done by Payment Service from `ClaimApproved`.

## Metrics and alerts

Every alert has a rule test and a section in the [runbook](../../docs/runbook-alerts.md); `MonitoringContractIT` fails the build when a rule or a dashboard panel uses a metric or label value this service no longer exposes.

| Metric | Alert | Why it is measured this way |
| --- | --- | --- |
| `policy.payment.results{event, outcome, attention}` | `PaymentNeedsAttention` when `attention="true"` grows | Money was collected without a matching premium: charged twice, cancelled installment, inactive policy. Every combination starts at 0, because Prometheus `increase()` ignores the first increment of a series that appears late |
| `policy.claim_submission.oldest.open.age` (seconds) | `ClaimSubmissionWaiting` above 30 minutes | Counted from submission, not from the last retry, which would reset the age every few minutes. Claims waiting for a reviewer are not counted |
| `policy.claim_submission.processed{outcome}` | `ClaimSubmissionFailed` when `outcome="FAILED_SYSTEM"` grows | Catches what the other two claim alerts miss: when every AI model is down but the AI Service still answers, a claim fails after about 3 minutes, long before the 30-minute mark and without opening a breaker. A photo that cannot be read is counted apart as `FAILED_UNREADABLE`, because that is not an incident. Failure codes this service does not know count as `FAILED_SYSTEM` |
| `resilience4j.circuitbreaker.*{name}` | `CircuitBreakerRejecting` when calls are rejected | Not based on the breaker state: a breaker leaves `open` only when somebody calls again, so it can stay open long after the other service has recovered |

## Where things are

| Item | Location |
| --- | --- |
| Migrations | `src/main/resources/db/migration` V1-V9. The next migration is **V10** |
| Avro classes | generated from `../../contracts/events` into `target/generated-sources/avro` |
| Architecture rules | `src/test/java/.../architecture/ArchitectureTest.java` |

Packages follow Payment Service (hexagonal), plus `adapter.in.scheduler` for the jobs and `adapter.out.ai` / `adapter.out.payment` for the HTTP clients. Annual limits per product benefit live in `policy.product_benefit_limit` (loaded by `mock-data/seed/policy_seed.sql`); a benefit with no row cannot be approved.
