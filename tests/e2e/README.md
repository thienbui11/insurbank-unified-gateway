# End-to-end tests

These tests run premium collection across both services, end to end, with no mocks between them. Each test starts with an installment that is due. It ends with the installment marked `PAID` in Policy Service, exactly one `SUCCEEDED` payment in Payment Service, and exactly one debit at the (simulated) bank.

```
policy.premium_schedule ─DuePremiumJob─▶ outbox ─relay─▶ premium-due.v1 ─▶ Payment Service ─▶ mock core bank
       ▲                                                                            │
       └──── PaymentResultConsumer ◀── payment.succeeded / failed.v1 ◀── relay ◀── outbox
```

## What runs

| Component | How |
| --- | --- |
| Policy Service | 2 processes running the real Spring Boot jar, profile `local` |
| Payment Service | 2 processes running the real Spring Boot jar, profile `local` (mock core bank, migration V5) |
| PostgreSQL 16 | One container per service (database per service) |
| Redis 7 | Container used for Payment's distributed lock |
| Kafka (KRaft) | `apache/kafka-native` container; 3 partitions per topic, plus `.DLT` topics |
| Schema Registry | `confluentinc/cp-schema-registry:7.9.1` container |

Everything runs in Testcontainers, so the tests need Docker but not `make infra-up`. The services run as separate JVM processes, as pods would in production. The two services share no code, so the test talks to them only through their databases and Kafka.

## Scenarios

| Test | What it proves |
| --- | --- |
| `shouldCollectEveryDueInstallmentExactlyOnce` | 20 due installments, with 2 pods of each service competing: every installment is `PAID`, exactly one `PremiumDue` is sent per installment, and each account is debited exactly once. |
| `shouldRecollectAfterInsufficientFundsAndReactivatePolicy` | With a zero balance, the payment fails with `INSUFFICIENT_FUNDS`, the installment goes `OVERDUE` and the policy enters `GRACE`. After a top-up, the scheduler re-collects on its own: the installment is `PAID`, the policy is back to `ACTIVE`, and the account is debited once (ADR-0014). |
| `shouldSettleLostBankResponseByReconciliationWithoutSecondDebit` | The bank debits the account, but its response is lost. The payment becomes `UNKNOWN`, which blocks any second payment for the installment. Reconciliation, often on the other pod, asks the bank, settles the payment as `SUCCEEDED` and emits `PaymentSucceeded`. Policy marks the installment `PAID`, and the account is debited once (ADR-0007, ADR-0012). |

After every test, the suite checks that no message ended up in a dead-letter topic.

Every money assertion is checked from all three sides:

- **Policy:** `last_payment_id` points at the payment.
- **Payment:** exactly one `SUCCEEDED` payment exists for the installment.
- **Bank:** exactly one approved `debit_request` with the same `bank_reference`, exactly one ledger debit, and a balance reduced by exactly one premium.

## Run it

Docker must be running. From the repository root, Windows (CMD or PowerShell) and Linux/macOS alike:

```bash
mvn -B -f services/payment-service/pom.xml package -DskipTests
mvn -B -f services/policy-service/pom.xml package -DskipTests
mvn -B -f tests/e2e/pom.xml verify
```

`make e2e` runs the same three commands. A run takes about 3 minutes, most of it spent starting the services.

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
- **The lost bank response is a switch in the mock bank, `insurbank.mock-bank.lost-response-account-refs`.** For those accounts the bank commits the debit and then throws, like a network failure after the bank has processed the request. The switch exists only in the `local`/`test` profiles, where the mock bank exists at all.
- **Test data is inserted with SQL** because policy issuance has no API yet. Each test uses its own policies and accounts, so the tests share one environment without interfering.
