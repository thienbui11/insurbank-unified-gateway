# Lệnh tắt cho phát triển local. Chạy `make help` để xem danh sách.
COMPOSE = docker compose -f infra/docker/docker-compose.yml --env-file .env

.PHONY: help infra-up infra-up-llm infra-down infra-reset infra-ps infra-logs \
        build-payment build-policy build-gateway e2e test-ai lint-ai seed-local

help: ## Liệt kê các lệnh
	@grep -E '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  %-16s %s\n", $$1, $$2}'

infra-up: ## Khởi động Postgres x3, Redis, Kafka, Schema Registry, Kafka UI, Keycloak (9000)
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

build-gateway: ## Build + test API Gateway (IT cần Docker cho Redis)
	mvn -B -f services/api-gateway/pom.xml verify

e2e: ## Test end-to-end: đóng gói jar Payment + Policy rồi chạy tests/e2e (cần Docker, không cần make infra-up)
	mvn -B -f services/payment-service/pom.xml package -DskipTests
	mvn -B -f services/policy-service/pom.xml package -DskipTests
	mvn -B -f tests/e2e/pom.xml verify

test-ai: ## Chạy test AI Service
	cd services/ai-intelligent-service && uv sync && uv run pytest

lint-ai: ## ruff + mypy cho AI Service
	cd services/ai-intelligent-service && uv run ruff check . && uv run --group datagen mypy src evals

seed-local: ## Nạp mock data vào DB local (chạy sau khi service đã migrate Flyway)
	$(COMPOSE) exec -T policy-db psql -U policy_app -d policy_db < mock-data/seed/policy_seed.sql
	$(COMPOSE) exec -T payment-db psql -U payment_app -d payment_db < mock-data/seed/payment_seed.sql
