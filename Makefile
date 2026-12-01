# Lệnh tắt cho phát triển local. Chạy `make help` để xem danh sách.
COMPOSE = docker compose -f infra/docker/docker-compose.yml --env-file .env

.PHONY: help infra-up infra-up-llm infra-down infra-reset infra-ps infra-logs \
        build-payment build-policy build-gateway test-ai lint-ai seed-local

help: ## Liệt kê các lệnh
	@grep -E '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  %-16s %s\n", $$1, $$2}'

infra-up: ## Khởi động Postgres x3, Redis, Kafka, Schema Registry, Kafka UI
	$(COMPOSE) up -d

infra-up-llm: ## Khởi động thêm Ollama (Vision LLM dự phòng)
	$(COMPOSE) --profile llm up -d

infra-down: ## Dừng hạ tầng, giữ volume
	$(COMPOSE) --profile llm down

infra-reset: ## Dừng và xóa toàn bộ volume dữ liệu local
	$(COMPOSE) --profile llm down -v

infra-ps: ## Trạng thái container
	$(COMPOSE) ps

infra-logs: ## Theo dõi log
	$(COMPOSE) logs -f --tail=100

build-payment: ## Build + test Payment Service
	mvn -B -f services/payment-service/pom.xml verify

build-policy: ## Build + test Policy Service
	mvn -B -f services/policy-service/pom.xml verify

build-gateway: ## Build API Gateway
	mvn -B -f services/api-gateway/pom.xml verify

test-ai: ## Chạy test AI Service
	cd services/ai-intelligent-service && uv sync && uv run pytest

lint-ai: ## ruff + mypy cho AI Service
	cd services/ai-intelligent-service && uv run ruff check . && uv run mypy src

seed-local: ## Nạp mock data vào DB local (chạy sau khi service đã migrate Flyway)
	$(COMPOSE) exec -T policy-db psql -U policy_app -d policy_db < mock-data/seed/policy_seed.sql
	$(COMPOSE) exec -T payment-db psql -U payment_app -d payment_db < mock-data/seed/payment_seed.sql
