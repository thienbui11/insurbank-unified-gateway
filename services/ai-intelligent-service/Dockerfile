# syntax=docker/dockerfile:1
# docker build -t insurbank/ai-intelligent-service services/ai-intelligent-service
#
# Khi chạy phải mount bảng giá và đặt PRICE_REFERENCE_PATH: bảng giá là dữ liệu của công ty bảo hiểm, đổi giá không cần
# build lại image. Migration chạy từ chính image này: alembic upgrade head
FROM python:3.12-slim AS build
COPY --from=ghcr.io/astral-sh/uv:0.5 /uv /usr/local/bin/uv
ENV UV_COMPILE_BYTECODE=1 UV_LINK_MODE=copy
WORKDIR /app
# --locked: uv.lock lệch pyproject.toml thì build đỏ, thay vì cài bản khác với bản đã test
COPY pyproject.toml uv.lock README.md ./
RUN --mount=type=cache,target=/root/.cache/uv uv sync --locked --no-dev --no-install-project
COPY src ./src
COPY prompts ./prompts
COPY alembic.ini ./
COPY alembic ./alembic
RUN --mount=type=cache,target=/root/.cache/uv uv sync --locked --no-dev

FROM python:3.12-slim
RUN useradd --create-home --uid 10001 app
WORKDIR /app
COPY --from=build --chown=app:app /app /app
ENV PATH="/app/.venv/bin:$PATH" PYTHONUNBUFFERED=1
# Ghi bằng số: Kubernetes không kiểm được một tên có phải root không, nên từ chối chạy (runAsNonRoot)
USER 10001
EXPOSE 8083
CMD ["uvicorn", "insurbank_ai.main:app", "--host", "0.0.0.0", "--port", "8083"]
