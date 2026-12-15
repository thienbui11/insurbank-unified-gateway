# OCR evaluation harness

Measures how well an invoice extractor reads Vietnamese hospital and garage invoices, and how much of what it gets wrong (or what a forger changed) the deterministic validator catches. Decision record: [ADR-0015](../../../docs/adr/0015-synthetic-ocr-evaluation.md). Design: [docs/plans/2026-12-05-ocr-eval-dataset-design.md](../../../docs/plans/2026-12-05-ocr-eval-dataset-design.md).

> **Scores measured on synthetic images, including simulated perspective, paper texture and shadow, may be higher than on real photos.** Real photos vary more in lighting, folds, ink and cameras than the generator simulates. The dataset has no real photos by design. Every report starts with this warning.

## Why synthetic data

Real invoices give no per-field ground truth, never tell you which ones were tampered with, and contain personal data that must not be sent to a free-tier LLM (ADR-0009). Invoices generated from a spec have ground truth by construction, are reproducible from a seed, and are fictional.

Labels do **not** come from the validator: `expected_findings` is looked up from a fixed table per tampering kind. A test then checks that the validator agrees with the labels on all 300 calibration invoices, which gives independent evidence for both sides.

## Workflow

Run from `services/ai-intelligent-service`:

```bash
uv sync
uv run --group datagen playwright install chromium     # once, for PNG rendering

# 1. Build a dataset (golden: the 12 claim cases; calibration: 300 invoices, seed 20261115)
uv run --group datagen python -m evals.datagen build --set calibration
uv run python -m evals.datagen build --set calibration --no-render     # HTML only, no browser

# 2. Score an extractor on it
uv run python -m evals.ocr run \
    --dataset ../../mock-data/claims/generated/gen1-seed20261115/calibration \
    --extractor fake:PERFECT

# 3. Score a real model (configured through .env; --limit N runs only the first N documents)
uv run python -m evals.ocr run --dataset ../../mock-data/claims/generated/gen1-seed20261115/golden --extractor ollama
uv run python -m evals.ocr run --dataset ../../mock-data/claims/generated/gen1-seed20261115/golden --extractor gemini --limit 3
```

`--extractor` takes `gemini`, `ollama` or `fake:<PROFILE>`. Real extractors are called directly, **not** through the fallback chain: the goal is to measure one specific model. On HTTP 429 the Gemini run waits 30 s x attempt number and retries (up to 5 times per document); Ollama is checked before the run (thinking models and a wrong pinned digest are rejected).

Long runs can be resumed. Every document is appended to `<out>/extractions.partial.jsonl` as soon as it is read (same row format as `extractions.jsonl`, flushed to disk). If the run dies, run the same command with `--resume`: documents already in the checkpoint are not sent to the model again, and their findings are recomputed from the stored reading (the checks are deterministic code). A checkpoint written by another model, digest, prompt version or dataset is refused, so two runs are never mixed. Without `--resume` an existing checkpoint is refused too. With a checkpoint, three documents in a row without an answer from the extractor (`ExtractorUnavailable`: Ollama down, daily Gemini quota spent) stop the run with exit code 1 instead of marking every remaining document as an error; a single isolated failure still counts as an extractor error. The checkpoint is deleted once the report is written.

To measure Qwen3-VL 8B on a GPU, use `evals/colab/ocr_ollama_t4.ipynb` (Colab T4, Ollama pinned to the compose version, reports and checkpoint on Google Drive). Upload a zip of the built `golden/` and `calibration/` folders first; the images are synthetic and labelled `data_class=SYNTHETIC`.

Reports are written to `<dataset>/reports/<extractor>/`, inside the git-ignored `generated/` folder: `report.json`, `report.md` and `extractions.jsonl` (one line per document: parsed extraction or `null`, error, the model's raw output, model, digest, prompt version). Fake extractors have nothing to compare, so no reports are committed.

The `evals`-marked test `tests/evals/test_real_extractors.py` runs the 12 golden documents through the provider in `VISION_PROVIDER` and only asserts that no extractor error occurs: `uv run pytest -m evals tests/evals`.

| Fake profile | Behaviour | What it proves |
| --- | --- | --- |
| `PERFECT` | Returns the printed text | Scorer and validator are correct on perfect input |
| `DROP_DIACRITICS` | Strips Vietnamese diacritics from text fields | Field metrics catch diacritic loss |
| `DIGIT_SWAP` | Misreads the leading digit of one money field | The validator catches most numeric misreads |
| `WORDS_COPY_DIGITS` | Writes the amount in words from the digits | A misread that slips past the checks: why week 6 reads twice |
| `MISSING_FIELDS` | Blanks one required field | `MISSING_REQUIRED_FIELD` |

## Metrics

All metrics are split by image quality profile (`CLEAN`, `PHONE`, `POOR`) and reported overall (`ALL`).

| Metric | Definition |
| --- | --- |
| Field accuracy | Exact match after Unicode NFC and whitespace collapsing; diacritics must match; money matches exactly, except `amount_in_words`, which is compared by value (both sides must `parse_words` to the same number, so "mốt"/"một" and "nghìn"/"ngàn" are equal; if either side cannot be parsed it is wrong). `amount_in_words_literal` compares the text verbatim and is reported only. Critical fields: `invoice_symbol`, `invoice_no`, `issue_date`, `seller_tax_code`, `buyer_name`, `subtotal`, `vat_amount`, `total_amount`, `amount_in_words`, line count, and `quantity`/`unit_price`/`amount` per line. Lines are compared by index; every field of an extra or missing line counts as wrong. `seller_name` is also reported. |
| Document accuracy | Share of documents with every critical field correct. |
| Caught (recall) | A tampered document is caught if the validator or the e-invoice lookup reports at least one of its expected codes (`evals/ocr/expectations.py`: the table label `expected_findings`, plus `EINVOICE_NOT_FOUND` when the registry has no entry for it, plus `EINVOICE_MISMATCH` when the tampering changed `issue_date` or `total_amount`). The codes are derived from how the spec was built, never by running the checks. Other codes are counted as unexpected codes. |
| False positive | A code reported on a clean document that the extractor read **exactly right**. If the extractor misread the document, the code is the validator catching a read error, counted separately. |
| Leak rate | Among documents on which the validator is silent: those with a wrong critical field or a tampering kind the week 5 checks should catch. **The most important metric.** |
| Not yet detectable | `DUPLICATE_INVOICE_NO` (Fraud Score, module 2) is reported apart, not as 0% recall. `UNKNOWN_TAX_CODE` is detectable since the e-invoice lookup (`einvoice_registry.json` next to the manifest, read by the CLI). |

An extractor error on one document marks that document as wrong on every field and is listed in the report; the run continues.

## Confidence calibration (`calibrate`)

Builds the measured per-field confidence table that the service looks up at runtime (`ConfidenceTable`, keyed by field and check situation). It never calls a model: it reads a stored run.

```bash
# 1. Run a real model on the 300-invoice calibration set (writes extractions.jsonl)
uv run python -m evals.ocr run --dataset <calibration dir> --extractor ollama
# 2. Build the table from that run
uv run python -m evals.ocr calibrate --dataset <calibration dir> \
    --run <calibration dir>/reports/ollama --out <table>.json
```

- Model, digest and prompt version come from `extractions.jsonl`. The recorded value always wins. If the run lacks the model or prompt version the command fails unless you pass `--model` / `--prompt-version`; a flag that differs from a recorded value is an error (equal is accepted). `--model-digest` is accepted only when no row has a `model_digest` key at all; nothing is guessed. A `null` digest is legitimate for Gemini. `--built-on YYYY-MM-DD` defaults to today.
- For each document the situation of every critical field is recomputed (`validate_detailed` plus the e-invoice registry next to the manifest); whether the field is correct comes from the scorer's `field_checks`.
- Documents are split by the trailing number of `doc_id`: **even builds the table, odd is held out**. A cell is `(field, situation) -> hits / n`; confidence is `(hits + 1) / (n + 2)`, and cells with fewer than 20 samples fall back to the field total (pooled over all situations of the build half).
- **ECE** (expected calibration error) is measured on the held-out half: for every (document, field) point, the table's confidence is compared with whether the field was right, in 10 equal-width bins over [0, 1], weighted by bin size. 0 is perfect; with no held-out points it is reported as 0 and the command refuses to write.
- Documents where the extractor failed (no extraction) are excluded from both halves and counted in the report.
- Outputs: the table JSON, and `<table>.report.md` with the ECE, the per-bin reliability table and the synthetic-data warning. The table is only valid for the exact model, digest and prompt it was built from, and carries the synthetic-data caveat above.

## Week 5 targets

Checked on every push by `tests/unit/ocr_eval/test_week5_targets.py` (no browser, about 3 seconds):

- `fake:PERFECT` on the golden and calibration sets (e-invoice lookup on): 100% field and document accuracy, 100% recall for the 7 detectable kinds (the 6 caught by the hard checks plus `UNKNOWN_TAX_CODE`, caught by the e-invoice lookup), no unexpected codes, no false positives, zero leak. The calibration set covers all 7 kinds.
- `fake:WORDS_COPY_DIGITS` with the lookup **off** (hard checks alone): invoices labelled `AMOUNT_WORDS_DIGITS` leak. If the scorer did not see this, the scorer would be wrong.
- `fake:WORDS_COPY_DIGITS` with the lookup **on**: every `AMOUNT_WORDS_DIGITS` invoice is caught (the registry keeps the original total, so it reports a mismatch) and nothing leaks.
- `fake:DROP_DIACRITICS`: lower `buyer_name`/`seller_name` accuracy, money fields unchanged.

## Layout

```text
evals/
├── colab/       # notebook to measure Qwen3-VL 8B on a Colab T4 GPU
├── datagen/     # spec → HTML → PNG → simulated photo; manifest, mock e-invoice registry
├── rag/         # clause retrieval: questions, metrics, CLI (week 7)
└── ocr/         # dataset loader, runner (through VisionExtractorPort, checkpointed), metrics, report, CLI
```

Import rule: only `datagen/render_png.py` imports Playwright and only `datagen/degrade.py` imports Pillow/numpy, so the default test run needs no browser and no image libraries.

## Clause retrieval (`evals/rag`, week 7)

Measures how well the lexical clause retriever (`PostgresLexicalClauseRetriever`) finds the right policy clause for a Vietnamese question. Design: [docs/plans/2026-12-15-claim-assessment-design.md](../../../docs/plans/2026-12-15-claim-assessment-design.md), section 5.5.

```bash
uv run alembic upgrade head
uv run python -m insurbank_ai.ingest_clauses ../../mock-data/policy-rules
uv run python -m evals.rag run          # needs PostgreSQL with clauses loaded (DATABASE_URL)
```

- `rag/questions.json`: 40 questions, each with a `product_version` and `expected_clause_ids`. Categories: customer-style paraphrase, unaccented, exclusions, explicit clause code, cross-clause, and version trap (SK content asked against `XE-2026.1`, expected list empty). The questions were written before any retrieval code ran and must not be tuned to the results.
- **hit@1**: the top result is an expected clause. **recall@3**: share of expected clauses found in the top 3. **MRR@10**: reciprocal rank of the first expected clause within the top 10. All three are averaged over the questions that have an expected clause.
- Version-trap questions have nothing to rank, so they are reported separately: how many returned nothing and how many returned something. The retriever never returns a clause of another version, but lexical overlap can still return clauses of the asked version; deciding that nothing is relevant is a job for a score threshold or the LLM, not for this baseline.
- Week 7 records a baseline and sets no threshold; week 8 compares hybrid search against it.
