# Lệnh tắt cho phát triển local. Chạy `make help` để xem danh sách.
ENV_FILE ?= .env
COMPOSE = docker compose -f infra/docker/docker-compose.yml --env-file $(ENV_FILE)
# promtool trong đúng image Prometheus mà Compose chạy, để số bản chỉ nằm ở một chỗ
PROMTOOL = $(COMPOSE) run --rm --no-deps -T --entrypoint promtool prometheus
PYTHON ?= python

.PHONY: help infra-up infra-up-llm infra-up-obs infra-down infra-reset infra-ps infra-logs observability-test \
        contracts-test image-smoke image-smoke-logs image-smoke-down \
        build-payment build-policy build-gateway e2e test-ai lint-ai seed-local

help: ## Liệt kê các lệnh
	@grep -E '^[a-zA-Z_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  %-16s %s\n", $$1, $$2}'

infra-up: ## Khởi động Postgres x3, Redis, Kafka, Schema Registry, Kafka UI, Keycloak (9000)
	$(COMPOSE) up -d

infra-up-llm: ## Khởi động thêm Ollama (Vision LLM dự phòng)
	$(COMPOSE) --profile llm up -d

infra-up-obs: ## Khởi động thêm giám sát: Prometheus (9090), Grafana (3000), kafka-exporter
	$(COMPOSE) --profile observability up -d

infra-down: ## Dừng hạ tầng, giữ volume
	$(COMPOSE) --profile llm --profile observability down

infra-reset: ## Dừng và xóa toàn bộ volume dữ liệu local
	$(COMPOSE) --profile llm --profile observability down -v

infra-ps: ## Trạng thái container
	$(COMPOSE) ps

infra-logs: ## Theo dõi log
	$(COMPOSE) logs -f --tail=100

observability-test: ## Test rule cảnh báo, kiểm dashboard và runbook (cần Docker, không cần make infra-up)
	$(PYTHON) -m doctest infra/observability/check.py
	$(PYTHON) infra/observability/check.py
	$(PROMTOOL) check config /etc/prometheus/prometheus.yml
	$(PROMTOOL) check rules /etc/prometheus/rules/insurbank.yml
	$(PROMTOOL) test rules /etc/prometheus/tests/insurbank_test.yml

contracts-test: ## So hợp đồng sự kiện với origin/main (không cần Docker)
	$(PYTHON) -m unittest discover -s contracts
	$(PYTHON) contracts/check.py

SMOKE = docker compose -p insurbank-smoke -f infra/docker/docker-compose.yml \
        -f infra/docker/docker-compose.smoke.yml --env-file .env.example
# Lần thử hỏng để lại container để xem log. Không tạo lại thì lần sau dùng DB đã migrate, migration vừa sửa không được chạy
SMOKE_FRESH = --force-recreate --always-recreate-deps

image-smoke: ## Build image của một service và khởi động với hạ tầng thật, VD: make image-smoke SERVICE=payment-service
	$(if $(SERVICE),,$(error Thiếu SERVICE, VD: make image-smoke SERVICE=payment-service))
	$(SMOKE) up --build --wait $(SMOKE_FRESH) $(SERVICE)
	$(SMOKE) down

image-smoke-logs: ## Trạng thái và log của lần chạy thử vừa thất bại
	$(SMOKE) ps -a
	$(SMOKE) logs --tail=200

image-smoke-down: ## Dọn lần chạy thử vừa thất bại
	$(SMOKE) down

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
