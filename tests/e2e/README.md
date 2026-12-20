# End-to-end tests

These tests run the two money flows across both services, end to end, with no mocks between them.

**Premium collection** (`PremiumCollectionEndToEndIT`). Each test starts with an installment that is due. It ends with the installment marked `PAID` in Policy Service, exactly one `SUCCEEDED` payment in Payment Service, and exactly one debit at the (simulated) bank.

```
policy.premium_schedule ─DuePremiumJob─▶ outbox ─relay─▶ premium-due.v1 ─▶ Payment Service ─▶ mock core bank
       ▲                                                                            │
       └──── PaymentResultConsumer ◀── payment.succeeded / failed.v1 ◀── relay ◀── outbox
```

**Claim payout** (`ClaimPayoutEndToEndIT`). Each test approves a claim over real HTTP with a signed JWT. It ends with the claim limit charged in Policy Service, exactly one `SUCCEEDED` disbursement per approved claim in Payment Service, and exactly one credit at the bank.

```
POST /v1/claims/{id}/approval ─▶ Policy (lock policy row, charge limit, outbox) ─relay─▶ claim.approved.v1
        ─▶ Payment Service (inbox + disbursement) ─▶ mock core bank credit
                         └─ lost response → UNKNOWN ─▶ reconciliation job (inquiry only)
```

## What runs

| Component | How |
| --- | --- |
| Policy Service | 2 processes running the real Spring Boot jar, profile `local` |
| Payment Service | 2 processes running the real Spring Boot jar, profile `local` (mock core bank, migrations V5 and V9) |
| PostgreSQL 16 | One container per service (database per service) |
| Redis 7 | Container used for Payment's distributed lock |
| Kafka (KRaft) | `apache/kafka-native` container; 3 partitions per topic, plus `.DLT` topics |
| Schema Registry | `confluentinc/cp-schema-registry:7.9.1` container |
| Token issuer | `E2eIssuer`, an in-test HTTP server that serves OIDC discovery and a JWKS and signs RS256 access tokens (stands in for Keycloak) |

Everything runs in Testcontainers, so the tests need Docker but not `make infra-up`. The services run as separate JVM processes, as pods would in production. The two services share no code, so the test talks to them only through their HTTP APIs, their databases and Kafka.

## Scenarios

| Test | What it proves |
| --- | --- |
| `shouldCollectEveryDueInstallmentExactlyOnce` | 20 due installments, with 2 pods of each service competing: every installment is `PAID`, exactly one `PremiumDue` is sent per installment, and each account is debited exactly once. |
| `shouldRecollectAfterInsufficientFundsAndReactivatePolicy` | With a zero balance, the payment fails with `INSUFFICIENT_FUNDS`, the installment goes `OVERDUE` and the policy enters `GRACE`. After a top-up, the scheduler re-collects on its own: the installment is `PAID`, the policy is back to `ACTIVE`, and the account is debited once (ADR-0014). |
| `shouldSettleLostBankResponseByReconciliationWithoutSecondDebit` | The bank debits the account, but its response is lost. The payment becomes `UNKNOWN`, which blocks any second payment for the installment. Reconciliation, often on the other pod, asks the bank, settles the payment as `SUCCEEDED` and emits `PaymentSucceeded`. Policy marks the installment `PAID`, and the account is debited once (ADR-0007, ADR-0012). |

| `shouldPayApprovedClaimExactlyOnce` | Case H1: a 21,838,000 VND inpatient claim is approved over HTTP, then the client retries the same request against the other Policy pod and gets the stored decision back (`Idempotent-Replayed: true`). Payment pays it once: one disbursement with key `claim:{claimId}`, one bank credit, balance up by exactly the approved amount. |
| `shouldNeverPayMoreThanRemainingLimitUnderConcurrentApprovals` | Case E2: 8,000,000 VND of the annual limit is left. Two claims (15 and 6 million) are each sent 10 times at once, spread over both Policy pods. Every retry of a claim gets the same decision, the limit ends exactly used up, and Payment credits exactly 8,000,000 VND in total, one credit per approved claim. |
| `shouldSettleLostCreditResponseByReconciliationWithoutSecondPayout` | The bank credits the account, but its response is lost. The disbursement becomes `UNKNOWN` and is never sent again. The reconciliation job asks the bank (`inquireCredit`) and settles it as `SUCCEEDED`: history `PENDING → PROCESSING → UNKNOWN → SUCCEEDED`, one credit, one ledger entry. |

After every test, the suite checks that no message ended up in a dead-letter topic.

Every money assertion is checked from all three sides:

- **Policy:** `last_payment_id` points at the payment.
- **Payment:** exactly one `SUCCEEDED` payment exists for the installment.
- **Bank:** exactly one approved `debit_request` with the same `bank_reference`, exactly one ledger debit, and a balance reduced by exactly one premium.

For claim payouts, the bank side is checked the same way: one successful `credit_request` per approved claim whose `bank_reference` matches the disbursement, one `CLAIM_PAYOUT` ledger credit each, and the exact final balance.

## Run it

Docker must be running. From the repository root, Windows (CMD or PowerShell) and Linux/macOS alike:

```bash
mvn -B -f services/payment-service/pom.xml package -DskipTests
mvn -B -f services/policy-service/pom.xml package -DskipTests
mvn -B -f tests/e2e/pom.xml verify
```

`make e2e` runs the same three commands. Each test class starts its own environment, so a run takes about 5 to 6 minutes, most of it spent starting the services. To run one class: `mvn -B -f tests/e2e/pom.xml verify -Dit.test=ClaimPayoutEndToEndIT`.

Options (Maven `-D` properties):

| Property | Default | Meaning |
| --- | --- | --- |
| `e2e.instances` | `2` | Processes per service |
| `e2e.payment.jar`, `e2e.policy.jar` | `services/<name>/target/<name>-0.1.0-SNAPSHOT.jar` | Jar to run |

Service logs are written to `tests/e2e/target/e2e-logs/<service>-<n>.log`. When a test fails, the last 60 lines of each log are printed, and CI uploads the whole folder as an artifact.

## Design notes

- **Contracts are registered from `contracts/events/*.avsc`.** The services run with `auto.register.schemas=false`, as in production, so a service whose generated classes drift from the contract fails here. The `.DLT` subjects are registered too: dead-letter publishing re-serializes Avro records.
- **Timings are shortened through command-line properties only; the service code is not changed.** The due-premium job runs every second instead of every minute, a retry happens after 5 seconds instead of 1 day, and reconciliation treats a payment as stuck after 3 seconds instead of 2 minutes.
- **The first pod of each service starts alone and runs Flyway, as in a rolling deploy.** If two Payment pods migrated at the same time, Payment's `CREATE INDEX CONCURRENTLY` (V6) would wait for the other pod's snapshot while that pod waits for Flyway's advisory lock.
- **The services verify real JWTs.** `E2eIssuer` generates an RSA key when the suite starts, and each service gets `--spring.security.oauth2.resourceserver.jwt.issuer-uri` pointing at it. The services download the discovery document and the JWKS and check the signature, `iss` and `exp` exactly as they would with Keycloak. The test calls the approval API as the week 10 Claim API will: a client-credentials token (`azp = claim-api`) with scope `claims:approve:auto`.
- **The lost bank response is a switch in the mock bank, `insurbank.mock-bank.lost-response-account-refs`.** For those accounts the bank commits the debit or the credit and then throws, like a network failure after the bank has processed the request. The switch exists only in the `local`/`test` profiles, where the mock bank exists at all.
- **Test data is inserted with SQL** because policy issuance has no API yet. Each test uses its own policies and accounts, so the tests share one environment without interfering.
