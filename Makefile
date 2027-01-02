# Lệnh tắt cho phát triển local. Chạy `make help` để xem danh sách.
ENV_FILE ?= .env
COMPOSE = docker compose -f infra/docker/docker-compose.yml --env-file $(ENV_FILE)
# promtool trong đúng image Prometheus mà Compose chạy, để số bản chỉ nằm ở một chỗ
PROMTOOL = $(COMPOSE) run --rm --no-deps -T --entrypoint promtool prometheus
PYTHON ?= python

.PHONY: help web-test web-preview web-check infra-up infra-up-llm infra-up-obs infra-down infra-reset infra-ps infra-logs observability-test \
        contracts-test security-scan image-smoke image-smoke-logs image-smoke-down k8s-test k8s-up k8s-images \
        k8s-deploy k8s-check k8s-scenarios k8s-logs k8s-down \
        build-payment build-policy build-gateway e2e test-ai lint-ai seed-local

help: ## Liệt kê các lệnh
	@grep -E '^[a-zA-Z0-9_-]+:.*?## ' $(MAKEFILE_LIST) | awk 'BEGIN {FS = ":.*?## "}; {printf "  %-16s %s\n", $$1, $$2}'

infra-up: ## Khởi động Postgres x3, Redis, Kafka, Schema Registry, Kafka UI, Keycloak (9000)
	$(COMPOSE) up -d

infra-up-llm: ## Khởi động thêm Ollama (Vision LLM dự phòng)
	$(COMPOSE) --profile llm up -d

infra-up-obs: ## Khởi động thêm giám sát: Prometheus (9090), Grafana (3000), kafka-exporter, Jaeger (16686)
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

web-test: ## Test JavaScript của trang web (cần Node 22 trở lên, không cần Docker)
	node --test "services/api-gateway/src/test/web/*.test.mjs"

web-preview: ## Mở trang web với hồ sơ mẫu ở 127.0.0.1:8099, không cần Docker
	node services/api-gateway/src/test/web/preview.mjs

web-check: ## Kiểm trang web bằng Chromium và chụp mọi trạng thái (cần uv sync --group datagen của AI Service)
	cd services/ai-intelligent-service && uv run --no-sync python ../api-gateway/src/test/web/check_page.py

contracts-test: ## So hợp đồng sự kiện với origin/main (không cần Docker)
	$(PYTHON) -m unittest discover -s contracts
	$(PYTHON) contracts/check.py

# Ghim bằng digest: tag của image đổi được, digest thì không.
# MSYS_NO_PATHCONV: Git Bash trên Windows không đổi /src thành đường dẫn Windows; đặt cho cả mvn thì mvn hỏng
OSV_SCANNER = MSYS_NO_PATHCONV=1 docker run --rm -v "$(CURDIR)":/src -w /src \
  ghcr.io/google/osv-scanner:v2.8.1@sha256:d643fe87a1690564aad3675d994a2b602b03ac8284f54ee832b2222d0c0c2612
JAVA_SERVICES = payment-service policy-service api-gateway

security-scan: ## Quét lỗ hổng thư viện của ba jar và uv.lock (cần Docker và mạng)
	@# Xóa SBOM cũ trước: Maven chạy offline thì plugin chỉ cảnh báo rồi bỏ qua, và bước quét sẽ xanh trên danh sách cũ
	@for s in $(JAVA_SERVICES); do rm -f services/$$s/target/classes/META-INF/sbom/application.cdx.json; \
	  mvn -B -q -f services/$$s/pom.xml generate-resources || exit 1; done
	$(OSV_SCANNER) scan source --config=infra/security/osv-scanner.toml \
	  $(foreach s,$(JAVA_SERVICES),--lockfile=services/$(s)/target/classes/META-INF/sbom/application.cdx.json) \
	  --lockfile=services/ai-intelligent-service/uv.lock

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

# Dữ liệu của cụm nằm trong bộ nhớ nên giá trị mẫu trong .env.example là đủ. Muốn dùng file khác: K8S_ENV_FILE=...
K8S_ENV_FILE ?= .env.example
K8S_INFRA = docker compose -p insurbank-k8s -f infra/docker/docker-compose.yml \
            -f infra/docker/docker-compose.k8s.yml --env-file $(K8S_ENV_FILE)

k8s-test: ## Test các script Kubernetes (không cần cụm)
	$(PYTHON) -m unittest discover -s infra/k8s

k8s-up: ## Dựng hạ tầng và cụm k3d (cần Docker, k3d, kubectl; không chạy cùng lúc với make infra-up)
	$(K8S_INFRA) up -d --wait policy-db payment-db ai-db redis kafka schema-registry keycloak
	$(K8S_INFRA) run --rm --no-deps -T kafka-init
	k3d cluster start insurbank || k3d cluster create --config infra/k8s/k3d.yaml

K8S_SERVICES = policy-service payment-service api-gateway ai-intelligent-service
K8S_OVERLAY ?= dev

k8s-images: $(K8S_SERVICES:%=k8s-image-%) ## Build bốn image để triển khai lên k3d

# Service Java build từ gốc repo vì cần contracts/. Bỏ provenance: nó ghi giờ build vào image nên ID đổi sau mỗi lần
# build dù code không đổi, và pod bị thay vô ích
k8s-image-%:
	docker build --provenance=false -t insurbank/$*:build -f services/$*/Dockerfile \
	  $(if $(filter ai-%,$*),services/$*,.)

k8s-deploy: ## Triển khai: schema, migration, rồi thay pod (K8S_OVERLAY=ci để chạy như CI)
	$(PYTHON) infra/k8s/deploy.py --overlay $(K8S_OVERLAY) --env-file $(K8S_ENV_FILE)

k8s-check: ## Kiểm đăng nhập, quyền chạy, schema và đường mạng sau khi triển khai
	$(PYTHON) infra/k8s/check.py --env-file $(K8S_ENV_FILE)

k8s-scenarios: ## Chứng minh không trừ tiền hai lần khi thay pod, triển khai bản lỗi hay mất pod
	$(PYTHON) infra/k8s/scenarios.py

k8s-logs: ## Trạng thái và log của cụm, để tìm lỗi
	-$(K8S_INFRA) ps -a
	-$(K8S_INFRA) logs --tail=60
	-kubectl --context k3d-insurbank -n insurbank get pods,jobs -o wide
	-kubectl --context k3d-insurbank -n insurbank get events --sort-by=.lastTimestamp
	-kubectl --context k3d-insurbank -n insurbank logs -l app.kubernetes.io/part-of=insurbank --prefix --tail=200 --ignore-errors

k8s-down: ## Xóa cụm k3d và hạ tầng của nó
	k3d cluster delete insurbank
	$(K8S_INFRA) down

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
