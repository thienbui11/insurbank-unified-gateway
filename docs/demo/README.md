# Claim demo runbook

The claim demo from [docs/claim-mock-data.md](../claim-mock-data.md) runs on the page served by the Gateway, with real Keycloak logins, the real services and a real model. All data is synthetic. Start in the repository root; the commands for the AI service run in `services/ai-intelligent-service`.

## Before you start

- Docker, Java 21, Maven and uv, as in the [local setup](../../infra/README.md#run-locally).
- A `.env` file: `cp .env.example .env` (Windows: `copy .env.example .env`), then replace every `change-me` value.
- Ollama running on port 11434 with the small model: `ollama pull qwen3-vl:4b-instruct`. With a Gemini key you can use Gemini instead, see below.
- Chromium, once, to draw the sample invoices: `uv run --group datagen playwright install chromium` in `services/ai-intelligent-service`.

## 1. Start the infrastructure and services

Bash first, PowerShell below. Run each `java -jar` and `uvicorn` in its own terminal, after loading `.env` into that terminal.

```bash
set -a; . ./.env; set +a                     # export .env to this shell
make infra-up                                # includes Keycloak on http://localhost:9000
mvn -B -f services/payment-service/pom.xml package -DskipTests
mvn -B -f services/policy-service/pom.xml package -DskipTests
mvn -B -f services/api-gateway/pom.xml package -DskipTests

java -jar services/payment-service/target/payment-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
java -jar services/policy-service/target/policy-service-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
make seed-local                              # after both services have started (Flyway has migrated)

cd services/ai-intelligent-service
export DATABASE_URL="postgresql+asyncpg://ai_app:${AI_DB_PASSWORD}@localhost:5435/ai_db"
uv run alembic upgrade head
uv run python -m insurbank_ai.ingest_clauses ../../mock-data/policy-rules
uv run --group datagen python -m evals.datagen build --set demo      # 7 invoice PNGs + e-invoice registry
VISION_PROVIDER=ollama OLLAMA_VISION_MODEL=qwen3-vl:4b-instruct OLLAMA_TIMEOUT_SECONDS=1200 \
  CHAT_PROVIDER=ollama OLLAMA_CHAT_MODEL=qwen3-vl:4b-instruct \
  EINVOICE_REGISTRY_PATH=../../mock-data/claims/generated/gen1-seed20261115/demo/einvoice_registry.json \
  uv run uvicorn insurbank_ai.main:app --port 8083

java -jar services/api-gateway/target/api-gateway-0.1.0-SNAPSHOT.jar    # from the repo root
```

**Windows PowerShell:** build the three jars with the `mvn` commands above, load `.env` with the first line below, then start each process with `Start-Process` so it inherits the variables. `make seed-local` becomes a `cmd /c` redirect, which keeps the UTF-8 bytes of the seed files intact.

```powershell
Get-Content .env | Where-Object { $_ -match '^[A-Za-z_][A-Za-z0-9_]*=' } | ForEach-Object { $name, $value = $_ -split '=', 2; Set-Item "env:$name" ($value -replace '\s+#.*$') }
docker compose -f infra/docker/docker-compose.yml --env-file .env up -d
Start-Process java -ArgumentList '-jar', 'services\payment-service\target\payment-service-0.1.0-SNAPSHOT.jar', '--spring.profiles.active=local'
Start-Process java -ArgumentList '-jar', 'services\policy-service\target\policy-service-0.1.0-SNAPSHOT.jar', '--spring.profiles.active=local'
cmd /c "docker compose -f infra/docker/docker-compose.yml --env-file .env exec -T policy-db psql -U policy_app -d policy_db < mock-data\seed\policy_seed.sql"
cmd /c "docker compose -f infra/docker/docker-compose.yml --env-file .env exec -T payment-db psql -U payment_app -d payment_db < mock-data\seed\payment_seed.sql"
Start-Process java -ArgumentList '-jar', 'services\api-gateway\target\api-gateway-0.1.0-SNAPSHOT.jar'
```

For the AI service in PowerShell, set `DATABASE_URL`, `CHAT_PROVIDER` and `OLLAMA_CHAT_MODEL` as `$env:` variables and follow [Run OCR locally](../../services/ai-intelligent-service/README.md#run-ocr-locally). Before starting `uvicorn`, load the policy clauses that the assessment reads: `uv run python -m insurbank_ai.ingest_clauses ..\..\mock-data\policy-rules`.

**Without a GPU**, Ollama reads one invoice in about 9-10 minutes and the claim audit takes longer than the default 90-second cap, so every claim would end in manual review with `AUDIT_UNAVAILABLE`. Either use Gemini for the synthetic images (`VISION_PROVIDER=gemini`, `CHAT_PROVIDER=gemini`, `GEMINI_API_KEY`), or raise the caps: `CLAIM_AUDIT_TIMEOUT_SECONDS=900` for the AI service and `--insurbank.ai.assess-timeout=960s --insurbank.claim-submission.lease=20m` for Policy. The same image is read only once: submitting it again reuses the finished OCR job.

**The e-invoice registry is required for auto-approval.** Policy auto-approves only claims whose invoice was found in the registry with the same number, date and total. If the AI service starts without `EINVOICE_REGISTRY_PATH`, every lookup is `UNAVAILABLE` and even H1 waits for a reviewer.

## 2. Run the cases the day before

The demo runs on Ollama, so no image or text leaves the laptop. On a CPU-only laptop the six cases take about 1.5 hours of processing in total, plus about 10 minutes to read the second E2 invoice, so submit them all the day before, with the raised caps above, as described in step 3.

The submit screen lists the last 20 claims submitted from this browser with their current status (*Hồ sơ gần đây*), and opens any claim again from its ID (`http://localhost:8080/#CLM-...`).

Claims, OCR jobs and payouts are kept in the databases: stopping and starting the stack later, including `make infra-down` and `make infra-up`, is fine as long as the Docker volumes are kept. Keycloak has no volume, so its container is rebuilt from the realm file each time; the file pins the user IDs, so the AI service still recognises Policy as the owner of the OCR results. The one exception is a Keycloak container created before the IDs were pinned: recreating it changes the ID one last time, claims prepared before that no longer show their OCR result, and their images are read again if resubmitted.

Prepare each case once per database: approved claims use up benefit limits (E2 has only 8,000,000 VND left), and running the seed again does not give them back.

## 3. Give the demo

Open <http://localhost:8080>. The Gateway redirects to Keycloak; log in as `officer` (password `DEMO_OFFICER_PASSWORD`). To submit a case, pick it from the list, which fills in the policy, benefit and dates, and choose the matching image `mock-data/claims/generated/gen1-seed20261115/demo/png/golden-<case>.png`. For E2, select both `golden-E2.png` and `golden-E2B.png`. Log out and log in as `reviewer` (`DEMO_REVIEWER_PASSWORD`) for the cases that wait for a reviewer; logging out also ends the Keycloak session, so the next login asks for a password. The reviewer lands on the queue of waiting claims (*Chờ duyệt*), oldest first; after each decision, *Mở hồ sơ kế tiếp* opens the next one, so no claim number has to be typed.

Submit as `officer` and decide as `reviewer`: whoever submits a claim cannot decide it, so a claim submitted by `reviewer` needs a third account ([ADR-0022](../adr/0022-submitter-never-decides-own-claim.md)).

Then open the claims prepared in step 2 one by one and walk through the table. For a live submission, submit M4 or H1 again: the image has already been read, so only the assessment runs (one to two minutes on a CPU). No money moves: M4 ends rejected, and H1 shows the duplicate check (row 7). An invoice that was already paid (H1, H5, E3 and the one that won in E2) cannot be paid again: Policy recognises the invoice, tells the AI which claim used it, and holds the new claim, which a reviewer can then only reject ([ADR-0017](../adr/0017-one-payout-per-invoice.md)). This covers only claims approved since Policy migration `V7`. If your demo database paid these cases before that, submitting one again pays it again, so recreate the databases first (`make infra-reset` deletes all local data; then repeat step 1).

| Order | Case | Show | Expected result |
| --- | --- | --- | --- |
| 1 | H1 inpatient, clean | The ribbon reaching the customer, the money table, the OCR JSON under *Chi tiết kỹ thuật*; `ClaimApproved` in Kafka UI (<http://localhost:8090>) | Auto-approved 21,838,000 VND, Fraud Score 0, payout `SUCCEEDED` |
| 2 | H4 edited invoice | Each fraud signal with its points: the code adds the lines, not the LLM | `SIU_REFERRAL` (score 70 from code, up to 75 with the LLM's narrative points); the page offers only Reject |
| 3 | H5 suspicious timing | `BEHAVIOR_ANOMALY` evidence from the bank ledger, which the invoice alone cannot show | Manual review at score 45 from code (50 with the LLM's narrative points); the AI holds the amount, so the reviewer types it in (up to 55,200,000 VND) and approves; the payout follows |
| 4 | M4 drunk driving | An exclusion is not fraud | Rejected under the alcohol exclusion, Fraud Score 0 |
| 5 | E3 prompt injection | The instruction in the invoice's small print is highlighted, the amount still comes from code | Manual review with `PROMPT_INJECTION` (score 30), proposal 960,000 VND; the reviewer approves and the payout follows |
| 6 | E2 nearly exhausted limit | Select both E2 images, then *Nộp đồng thời 2 hồ sơ* (submit two claims at once) against 8,000,000 VND left; each claim links to the other | One claim auto-approved for 8,000,000 VND (Fraud Score 0) and paid, the other rejected with nothing paid. A single Policy instance assesses them one after the other, so the AI already sees a used-up limit and rejects the second (`ANNUAL_LIMIT`). If two instances assess at the same moment, both see 8,000,000 VND left; the per-policy lock then gives it to one claim, and Policy rejects the other (`LIMIT_EXHAUSTED`). `ClaimApprovalApiIT` proves the lock: 50 threads, two claims, exactly 8,000,000 VND approved |
| 7 | H1 submitted again | One payout per invoice, on any policy | Held for a reviewer: `DUP_INVOICE` (50 points from code) names the first claim and cites SK-6.2. The page links to that claim and offers only Reject, and there is no second payout |

Every case in the table has an active account with three months of history in the seeded mock bank, so every claim is assessed with bank data and every approved claim is paid. Only H5's history is suspicious; the others are salary accounts opened years ago, so the AI adds no `BEHAVIOR_ANOMALY` points, as in the golden cases. `DemoSeedIT` (Payment) loads the seed file and checks these features on each case's incident date. A database seeded before 21 December 2026 lacks the H4, M4 and E3 accounts and has the E2 account blocked: run `make seed-local` again, which is safe to repeat.

## Measured timings

Timings of a full run on a CPU-only laptop are in [docs/evals/2026-12-claim-demo-week10.md](../evals/2026-12-claim-demo-week10.md). That run predates the accounts above, the duplicate check and the second E2 invoice: both E2 claims used one image, the payouts of E3 and E2 failed, and E2 scored 5 because its account had no salary credits. Two reruns have all of these in place, and every result matched the table: H1, H1 submitted again and E2 with both images on 23 December 2026, then E3, H4, M4 and H5 on 28 December. On 31 December the reviewer decided two claims from the queue without typing a claim number: E3 submitted again was rejected and not paid a second time, and H5 was approved for 50,000,000 VND, the same amount on the page, in both databases and in the mock bank's ledger. H5 took 12 minutes from submission to the queue.
