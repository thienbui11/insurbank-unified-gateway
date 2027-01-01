# End-to-end tests

These tests run the money flows across Policy Service and Payment Service, end to end, with no mocks between the two. Only AI Service is replaced, by an HTTP stub, in the claim submission tests.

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
                         ├─ lost response → UNKNOWN ─▶ reconciliation job (inquiry only)
                         └─ rejected → FAILED ─▶ POST /v1/disbursements/{id}/retry (a reviewer) ─▶ new disbursement
```

**Claim submission** (`ClaimSubmissionEndToEndIT`). Each test uploads an invoice image the way the web page does behind the Gateway (a user token from the `insurbank-web` client). It ends with the submission decided, exactly one AI assessment, and exactly one `SUCCEEDED` disbursement and one bank credit.

```
POST /v1/claims (image) ─▶ Policy ─▶ AI stub: POST /v1/ocr/invoices
ClaimSubmissionJob (every pod): OCR job status ─▶ Payment: behaviour features (Policy's own token) ─▶ AI stub: assess
        ─▶ auto-approve (limit charged, outbox) or AWAITING_REVIEW ─▶ POST /v1/claims/{id}/review
        ─relay─▶ claim.approved.v1 ─▶ Payment Service ─▶ mock core bank credit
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
| Jaeger | `jaegertracing/jaeger:2.23.0` container; every pod sends its traces to it, and the tests read them back (`E2eJaeger`) |
| Token issuer | `E2eIssuer`, an in-test HTTP server that serves OIDC discovery, a JWKS and a client-credentials token endpoint, and signs RS256 access tokens (stands in for Keycloak) |
| AI Service | `E2eAiStub`, an in-test HTTP server with the contract shape of `POST /v1/ocr/invoices`, `GET /v1/ocr/jobs/{jobId}` and `POST /v1/claims/assess` (`contracts/openapi/ai-service.yaml`). It returns the golden-case reports for H1 and H5, and a `DUP_INVOICE` report when Policy names the claim that already used the invoice |

Everything runs in Testcontainers, so the tests need Docker but not `make infra-up`. The services run as separate JVM processes, as pods would in production. The two services share no code, so the test talks to them only through their HTTP APIs, their databases and Kafka.

## Scenarios

| Premium collection | What it proves |
| --- | --- |
| `shouldCollectEveryDueInstallmentExactlyOnce` | 20 due installments, with 2 pods of each service competing: every installment is `PAID`, exactly one `PremiumDue` is sent per installment, and each account is debited exactly once. |
| `shouldRecollectAfterInsufficientFundsAndReactivatePolicy` | With a zero balance, the payment fails with `INSUFFICIENT_FUNDS`, the installment goes `OVERDUE` and the policy enters `GRACE`. After a top-up, the scheduler re-collects on its own: the installment is `PAID`, the policy is back to `ACTIVE`, and the account is debited once (ADR-0014). |
| `shouldSettleLostBankResponseByReconciliationWithoutSecondDebit` | The bank debits the account, but its response is lost. The payment becomes `UNKNOWN`, which blocks any second payment for the installment. Reconciliation, often on the other pod, asks the bank, settles the payment as `SUCCEEDED` and emits `PaymentSucceeded`. Policy marks the installment `PAID`, and the account is debited once (ADR-0007, ADR-0012). |
| `shouldShowOneInstallmentAsOneTrace` | One premium is one trace with exactly six spans, from `PremiumDue` in Policy through the outbox, Kafka and the bank debit back to Policy. Every span except the first has its parent in the trace (ADR-0025). |
| `shouldStaySilentWhileIdle` | For 30 seconds without a transaction, the scheduled jobs and the readiness probes add no trace. |
| `shouldKeepAccountAndCustomerOutOfTraces` | After one successful and one failed collection, nothing Jaeger holds contains the account reference, the customer reference, the amount or a full URL. |

| Claim payout | What it proves |
| --- | --- |
| `shouldPayApprovedClaimExactlyOnce` | Case H1: a 21,838,000 VND inpatient claim is approved over HTTP, then the client retries the same request against the other Policy pod and gets the stored decision back (`Idempotent-Replayed: true`). Payment pays it once: one disbursement with key `claim:{claimId}`, one bank credit, balance up by exactly the approved amount. |
| `shouldNeverPayMoreThanRemainingLimitUnderConcurrentApprovals` | Case E2: 8,000,000 VND of the annual limit is left. Two claims (15 and 6 million) are each sent 10 times at once, spread over both Policy pods. Every retry of a claim gets the same decision, the limit ends exactly used up, and Payment credits exactly 8,000,000 VND in total, one credit per approved claim. |
| `shouldSettleLostCreditResponseByReconciliationWithoutSecondPayout` | The bank credits the account, but its response is lost. The disbursement becomes `UNKNOWN` and is never sent again. The reconciliation job asks the bank (`inquireCredit`) and settles it as `SUCCEEDED`: history `PENDING → PROCESSING → UNKNOWN → SUCCEEDED`, one credit, one ledger entry. |
| `shouldPayBlockedAccountAfterRetryFromEitherPod` | The bank rejects the payout because the account is blocked. A claims officer's token cannot retry it (`403`). After the account is unblocked, ten retries at once, spread over both Payment pods, all return the same new disbursement. The bank credits once, and the claim limit stays charged once (ADR-0023). |
| `shouldTraceApprovalFromCallerToBankCredit` | The caller sends its own `traceparent` with the approval. The same trace holds the HTTP request, the outbox wait, the Kafka consumer and the bank credit (ADR-0025). |

| Claim submission | What it proves |
| --- | --- |
| `shouldAutoApproveCleanClaimAndPayItExactlyOnce` | Case H1: the same submission (same `Idempotency-Key`, image and fields) is sent 6 times at once over both Policy pods. All six get `202` with the same claim id, exactly one of them created it, and AI got one OCR job. Reusing the key with other content gets `422`. Payment computes clean behaviour features from the seeded salary account, AI assesses once (fraud score 0), and the job auto-approves 21,838,000 VND as `system:auto`. Payment pays it once. |
| `shouldRouteBehaviourAnomalyToReviewerAndPayOnceAfterApproval` | Case H5: a 40-day-old account with no salary, where two people transfer money in two days before the annual premium. AI must receive exactly `accountAgeDays = 40`, `salaryCredits3m = 0`, `thirdPartyCreditBeforePremium = true`, as Payment computed them from the ledger. The report (fraud score 50, no proposed amount) puts the claim in `AWAITING_REVIEW`. A review without an amount gets `422 CLAIM_AMOUNT_REQUIRED`: Java never invents an amount. The reviewer approves 55,200,000 VND, retries on the other pod (`Idempotent-Replayed: true`), and Payment pays once. |
| `shouldBlockResubmittedInvoiceAfterPayoutAndCreditOnce` | The invoice of a paid H1 claim is scanned again and submitted through the other Policy pod. Policy tells AI which claim used it (`duplicateOfClaimId`), the report scores 50 with `DUP_INVOICE`, and the claim waits for a reviewer. Approving it returns `422 DUPLICATE_INVOICE`. The limit is used once, and the bank credits once (ADR-0017). |
| `shouldPayOneInvoiceOnceAcrossTwoPoliciesAndPods` | Two policies submit the same invoice at the same moment through two pods. One claim is approved and paid once. The other waits for a reviewer and names the winner; its policy has no money decision, no disbursement and no bank credit. |

After every test, the suite checks that no message ended up in a dead-letter topic. The claim submission tests also check that every call to AI carried Policy's own client-credentials token (`azp = policy-service`), never the user's token.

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

`make e2e` runs the same three commands. Each of the three test classes starts its own environment, so a run takes about 8 minutes, most of it spent starting the services. To run one class: `mvn -B -f tests/e2e/pom.xml verify -Dit.test=ClaimPayoutEndToEndIT`.

Options (Maven `-D` properties):

| Property | Default | Meaning |
| --- | --- | --- |
| `e2e.instances` | `2` | Processes per service |
| `e2e.payment.jar`, `e2e.policy.jar` | `services/<name>/target/<name>-0.1.0-SNAPSHOT.jar` | Jar to run |

Service logs are written to `tests/e2e/target/e2e-logs/<service>-<n>.log`. When a test fails, the last 60 lines of each log are printed, and CI uploads the whole folder as an artifact.

## Design notes

- **Contracts are registered from `contracts/events/*.avsc`.** The services run with `auto.register.schemas=false`, as in production, so a service whose generated classes drift from the contract fails here. The `.DLT` subjects are registered too: dead-letter publishing re-serializes Avro records.
- **Timings are shortened through command-line properties only; the service code is not changed.** The due-premium job runs every second instead of every minute, a retry happens after 5 seconds instead of 1 day, and reconciliation treats a payment as stuck after 3 seconds instead of 2 minutes.
- **Pods get HTTP ports from 20000-29999, not from the OS (`new ServerSocket(0)`).** An OS-assigned port comes from the dynamic range (Windows 49152-65535, Linux 32768-60999). Between the moment the test frees it and the moment Spring binds it (15 to 30 seconds), an outbound JDBC, Kafka or Redis connection can be given the same port, and the pod dies with "Port ... already in use". No connection is assigned a port outside the dynamic range, so this cannot happen there.
- **The first pod of each service starts alone and runs Flyway, as in a rolling deploy.** If two Payment pods migrated at the same time, Payment's `CREATE INDEX CONCURRENTLY` (V6) would wait for the other pod's snapshot while that pod waits for Flyway's advisory lock.
- **The services verify real JWTs.** `E2eIssuer` generates an RSA key when the suite starts, and each service gets `--spring.security.oauth2.resourceserver.jwt.issuer-uri` pointing at it. The services download the discovery document and the JWKS and check the signature, `iss` and `exp` exactly as they would with Keycloak. The test calls the approval API as the week 10 Claim API will: a client-credentials token (`azp = claim-api`) with scope `claims:approve:auto`.
- **The lost bank response is a switch in the mock bank, `insurbank.mock-bank.lost-response-account-refs`.** For those accounts the bank commits the debit or the credit and then throws, like a network failure after the bank has processed the request. The switch exists only in the `local`/`test` profiles, where the mock bank exists at all.
- **Test data is inserted with SQL** because policy issuance has no API yet. Each test uses its own policies and accounts, so the tests share one environment without interfering. Dates are relative to the day of the run (the behaviour features look at the 3 months before the event date), so the seed files in `mock-data/seed`, which use fixed 2026 dates, are not used.
- **AI Service is a stub, on purpose.** The real service needs Gemini or Ollama, and on a CPU one claim takes 10 to 25 minutes ([demo report](../../docs/evals/2026-12-claim-demo-week10.md)). The AI side has its own unit and integration tests and evals on the 12 golden cases. What these tests prove is the Java side around it: what Policy sends (token, `Content-Length` on the upload, `Idempotency-Key` `claim:{claimId}:assess:{hash}`, `X-Correlation-Id`, behaviour features, no unknown fields), that two pods running the job assess each claim once, and what Policy does with the report. The stub picks the report by the `doc_id` text chunk that the data generator writes on the golden PNGs (`golden-H1`, `golden-H5`). The golden images are not in git (they are regenerated from a seed, ADR-0015), so each test builds a small PNG with the same two text chunks, `data_class=SYNTHETIC` and `doc_id`, plus two of its own: `invoice_no`, which the stub returns as the number it "read", and a random `scan_id`, so that a second scan of the same invoice is a different file. The stub never reads pixels. It returns the reports fixed by `mock-data/claims/golden_cases.json` and does not compute a fraud score. The behaviour features are checked on the request AI received.
- **Policy gets its token like it would from Keycloak.** `E2eIssuer` registers the `policy-service` client with a secret generated per run and the scope `accounts:behavior:read`. Policy pod *n* calls Payment pod *n* for behaviour features, and Payment checks the scope on that token.
