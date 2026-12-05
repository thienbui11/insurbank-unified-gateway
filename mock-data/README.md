# Mock data

**All data here is fictional.** Names, tax codes, policy numbers, licence plates and accounts are made up. This is the only data allowed to be sent to the Gemini free tier (ADR-0009).

Full business explanation (in Vietnamese): [docs/claim-mock-data.md](../docs/claim-mock-data.md).

```text
mock-data/
├── policy-rules/
│   ├── SK-2026.1.md            # "An Tâm Sức Khỏe" (health) policy rules: source for PDF rendering and pgvector ingestion
│   └── XE-2026.1.md            # "An Tâm Xe" (motor) policy rules
├── price_reference.csv          # Reference price list (detects inflated costs)
├── claims/
│   ├── golden_cases.json        # 12 cases with expected outcomes: source for tests and evals
│   ├── invoices/                # Expected OCR results (InvoiceExtraction) for the detailed cases
│   ├── transactions/            # 3-month transaction history sent by Java (case H5)
│   └── images/                  # Invoice images rendered with Playwright (not committed, see .gitignore)
└── seed/
    ├── policy_seed.sql          # policy_db: products, 12 policies, premium schedules
    └── payment_seed.sql         # payment_db: mock core bank accounts and ledger, collected payments
```

## Usage

1. Start the infrastructure: `make infra-up`.
2. Run Policy Service and Payment Service once with the `local` profile so Flyway creates the tables.
3. Run `make seed-local` to load `seed/*.sql`.
4. AI Service: the ingestion script (week 6) renders `policy-rules/*.md` to PDF, chunks it by clause id and loads it into pgvector with metadata `{product, clause_id, version, effective_from}`.

## Conventions

- "Today" in the demo scenario is fixed at **2026-11-15** so results are reproducible.
- Amounts are whole VND, with no fractional part.
- Ids are hand-written UUIDv7 values following `0193f000-0000-7000-8000-000000000NNN` for easy debugging.
- Fraud Score weights and thresholds are demo assumptions (**[GĐ-8]**) and will be calibrated with data.
