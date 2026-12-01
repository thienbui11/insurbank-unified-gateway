# AI Intelligent Service

Python 3.12 + FastAPI + LangChain + pgvector. Ba module: **OCR hóa đơn** (Vision LLM), **Claim RAG + Fraud Score**, **Cross-sell pitch**. Kiến trúc Hexagonal giống bên Java; LLM, Vision và pgvector chỉ là adapter sau `typing.Protocol`.

```bash
uv sync                       # cài dependency (tạo .venv)
uv run pytest                 # unit test (mặc định bỏ qua integration, evals)
uv run pytest -m evals        # đo chất lượng trên mock-data/claims/golden_cases.json
uv run ruff check . && uv run mypy src
uv run uvicorn insurbank_ai.main:app --reload --port 8083
```

```text
src/insurbank_ai/
├── domain/            # dataclass thuần: Invoice, Claim, FraudSignal (quy tắc điểm deterministic)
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
│   ├── pii/           # masking trước khi gửi LLM
│   └── fakes/         # adapter giả cho test/CI
├── api/v1/            # router + schema Pydantic (chỉ ở biên HTTP)
├── core/              # config, container, logging, metrics
└── main.py
prompts/               # prompt có version: ocr_invoice.v1.md, claim_audit.v1.md, cross_sell.v1.md
alembic/               # migration ai_db (policy_chunks vector, claim_assessments) — Tuần 5
tests/{unit,integration,evals}/
```

Quy tắc: chỉ gửi dữ liệu trong `mock-data/` lên Gemini free tier (ADR-0009). Fraud Score tính bằng code, LLM tối đa 10 điểm (ADR-0010).
