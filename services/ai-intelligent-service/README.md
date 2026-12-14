# AI Intelligent Service

Python 3.12 + FastAPI + SQLAlchemy/Alembic + pgvector. Three modules: **invoice OCR** (asynchronous jobs; Vision LLM through plain httpx adapters: Gemini first, Qwen3-VL 8b-instruct on Ollama as availability fallback), **Claim RAG + Fraud Score** (planned, LangChain), and **cross-sell pitch**. Same hexagonal architecture as the Java services; the LLM, Vision model and pgvector are just adapters behind `typing.Protocol`.

```bash
uv sync                       # install dependencies (creates .venv)
uv run pytest                 # unit tests (integration, evals and render are skipped by default)
uv run pytest -m evals        # measure quality on mock-data/claims/golden_cases.json
uv run ruff check . && uv run --group datagen mypy src evals
uv run --group datagen pytest -m render   # real Chromium rendering of synthetic invoices
uv run uvicorn insurbank_ai.main:app --reload --port 8083
```

```text
src/insurbank_ai/
├── domain/            # plain dataclasses: Invoice, Claim, FraudSignal (deterministic scoring rules)
├── application/
│   ├── ports/         # VisionExtractorPort, ChatLLMPort, PolicyRuleRetrieverPort, ...
│   ├── ocr/           # Module 1
│   ├── claim/         # Module 2
│   └── crosssell/     # Module 3
├── infrastructure/
│   ├── llm/           # gemini_vision, ollama_vision, fallback, chat_llm
│   ├── vectorstore/   # pgvector_retriever
│   ├── persistence/   # SQLAlchemy 2.0 async
│   ├── messaging/     # confluent-kafka + AvroDeserializer
│   ├── pii/           # masking before anything is sent to an LLM
│   └── fakes/         # fake adapters for tests/CI
├── api/v1/            # routers + Pydantic schemas (HTTP boundary only)
├── core/              # config, container, logging, metrics
└── main.py
prompts/               # versioned prompts (highest active wins): ocr_invoice.v3.md, claim_audit.v1.md, ...
alembic/               # ai_db migrations (0001: ocr_job), run with `uv run alembic upgrade head`
evals/                  # OCR evaluation harness (dev tool, not shipped; ADR-0015), see evals/README.md
tests/{unit,integration,evals}/
```

**Status (week 6):** asynchronous invoice OCR is exposed over HTTP. A client posts an image and gets
`202 Accepted` with a job id; a worker inside the service reads the image with a Vision LLM (Gemini first,
local Qwen3-VL on Ollama as availability fallback), runs deterministic checks in code, looks the invoice up in
a (synthetic) e-invoice registry, attaches measured per-field confidence, and stores the result; the client
polls `GET /v1/ocr/jobs/{jobId}`. Contract: [`contracts/openapi/ai-service.yaml`](../../contracts/openapi/ai-service.yaml),
design: [ADR-0016](../../docs/adr/0016-vision-ocr-fallback-and-async.md). The
[OCR evaluation harness](evals/README.md) scores extractors on synthetic invoices with known ground truth.

### Async OCR API

| Call | Result |
| --- | --- |
| `POST /v1/ocr/invoices` (multipart `image` PNG/JPEG ≤ 5 MB, `invoiceType`) | `202 {jobId, status}`, `Location: /v1/ocr/jobs/{jobId}`, `Retry-After: 5`; the same image from the same owner returns the existing job |
| `GET /v1/ocr/jobs/{jobId}` | `200 {status, result, extractor, ...}`; another owner's job is `404` (no existence leak) |
| Errors | RFC 9457 `application/problem+json`: `400` (malformed multipart), `401`, `404`, `411` (no `Content-Length`), `413`, `415`, `422` |

- **Auth:** JWT bearer verified against the issuer's JWKS (`JWT_ISSUER_URI`, signature + `iss` + `exp`).
  The job owner is the (`azp`, `sub`) pair, never a client-supplied header.
- **Money** is a decimal string in JSON (`"16300000"`, `"1000.5"`), never a float.
- **Data gate:** only PNGs labelled `data_class=SYNTHETIC` can reach Gemini; anything else is read locally.
- **Jobs** live in `ai_db.ocr_job` (Alembic). Claiming uses `FOR UPDATE SKIP LOCKED` with a lease, the model is
  called outside any transaction, and results are written only if the lease token still matches, so each job
  finishes exactly once even with several instances. Finished jobs are purged after 7 days (audit metadata kept).
- `field_confidence` is the measured accuracy for that field from calibration (same model, digest, prompt and
  check situation), not a score the LLM reports about itself; without a matching table it is `null`.

### Run OCR locally

```bash
make infra-up                        # from the repo root: PostgreSQL ai_db on port 5435
ollama pull qwen3-vl:4b-instruct     # or qwen3-vl:8b-instruct with a GPU
cd services/ai-intelligent-service
uv run alembic upgrade head          # creates ocr_job
uv run --group datagen python -m evals.datagen build --set golden   # 12 synthetic invoice PNGs + e-invoice registry
VISION_PROVIDER=ollama OLLAMA_VISION_MODEL=qwen3-vl:4b-instruct OLLAMA_TIMEOUT_SECONDS=900 \
  EINVOICE_REGISTRY_PATH=../../mock-data/claims/generated/gen1-seed20261115/golden/einvoice_registry.json \
  uv run uvicorn insurbank_ai.main:app --port 8083
```

Windows PowerShell:

```powershell
cd services\ai-intelligent-service
uv run alembic upgrade head
uv run --group datagen python -m evals.datagen build --set golden
$env:VISION_PROVIDER = "ollama"; $env:OLLAMA_VISION_MODEL = "qwen3-vl:4b-instruct"; $env:OLLAMA_TIMEOUT_SECONDS = "900"
$env:EINVOICE_REGISTRY_PATH = "..\..\mock-data\claims\generated\gen1-seed20261115\golden\einvoice_registry.json"
uv run uvicorn insurbank_ai.main:app --port 8083
```

The build needs Chromium once (`uv run --group datagen playwright install chromium`, see
[evals/README.md](evals/README.md)). Without `EINVOICE_REGISTRY_PATH` there is no registry: every lookup is
`UNAVAILABLE`, so every job comes back with `review_required: true`.

`VISION_PROVIDER=gemini` adds Gemini in front of Ollama (needs `GEMINI_API_KEY`); `fake` is for tests only.
Requests need a token from the issuer in `JWT_ISSUER_URI` (default `http://localhost:9000/realms/insurbank`).
On a CPU the 4b model takes minutes per invoice and has no calibrated confidence table, so `field_confidence`
is `null`. All invoices in this repository are synthetic.

Rules: only synthetic data may be sent to the Gemini free tier: text goes through PII masking, images must carry the `SYNTHETIC` PNG label (ADR-0016). The Fraud Score is computed in code; the LLM contributes at most 10 points (ADR-0010).
