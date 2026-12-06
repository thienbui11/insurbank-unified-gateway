# AI Intelligent Service

Python 3.12 + FastAPI + LangChain + pgvector. Three modules: **invoice OCR** (Vision LLM), **Claim RAG + Fraud Score**, and **cross-sell pitch**. Same hexagonal architecture as the Java services; the LLM, Vision model and pgvector are just adapters behind `typing.Protocol`.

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
prompts/               # versioned prompts: ocr_invoice.v1.md, claim_audit.v1.md, cross_sell.v1.md
alembic/               # ai_db migrations (policy_chunks vectors, claim_assessments), week 5
evals/                  # OCR evaluation harness (dev tool, not shipped; ADR-0015), see evals/README.md
tests/{unit,integration,evals}/
```

**Status (week 5):** deterministic invoice checks (`domain/invoice`), `VisionExtractorPort` with a fake extractor,
and an [OCR evaluation harness](evals/README.md) on synthetic invoices with known ground truth and tampering labels.
Gemini and Ollama adapters come in week 6.

Rules: only data from `mock-data/` may be sent to the Gemini free tier (ADR-0009). The Fraud Score is computed in code; the LLM contributes at most 10 points (ADR-0010).
