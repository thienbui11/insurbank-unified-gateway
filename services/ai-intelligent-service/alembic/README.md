Alembic migrations for `ai_db` (PostgreSQL + pgvector).

- `0001_create_ocr_job`: the `ocr_job` table backing the async OCR API (design section 5.7): status/type CHECKs, the `uq_ocr_job_active_image` partial unique index (idempotent resubmit) and the `ix_ocr_job_claimable` index used by the worker's `FOR UPDATE SKIP LOCKED` claim.
- Later weeks add the `vector` extension, `policy_chunks` and `claim_assessments` as new versions. A version already on `main` is immutable; change a schema by adding a new version.

`env.py` reads `DATABASE_URL` (falls back to the app settings) and runs migrations with an async engine.

```bash
make infra-up                                    # local ai_db on host port 5435
DATABASE_URL=postgresql+asyncpg://ai_app:change-me-ai@localhost:5435/ai_db uv run alembic upgrade head
uv run alembic upgrade head --sql                # offline mode: print the DDL, no database needed
uv run pytest -m integration                     # migration tests, need Docker (Testcontainers)
```
