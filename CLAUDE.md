# CLAUDE.md: InsurBank Unified Gateway

Hướng dẫn thường trực cho Claude Code trong repo này. Đọc hết trước khi sửa code. Mỗi service có thêm `CLAUDE.md` riêng trong `services/<tên>/`.

## Dự án là gì

Portfolio để Thien (Java dev bảo hiểm) ứng tuyển **Java Backend / AI Engineer khối ngân hàng, FinTech**. Nghiệp vụ Bancassurance: thu phí bảo hiểm tự động từ tài khoản ngân hàng (auto-debit), thẩm định bồi thường bằng AI, chào bán chéo.

Vì là portfolio phỏng vấn ngân hàng: **mọi lựa chọn thiết kế phải giải thích được trong 1-2 câu**. Khi viết code có quyết định không hiển nhiên, ghi lý do ngắn trong Javadoc/docstring hoặc PR, và cập nhật/thêm ADR nếu quyết định thay đổi.

Ba yêu cầu phi chức năng, theo thứ tự ưu tiên:
1. **Không bao giờ trừ tiền hai lần** cho cùng một kỳ phí (client retry, Kafka giao lặp, pod crash).
2. **Không mất sự kiện** giữa DB và Kafka.
3. **AI giải thích và kiểm toán được**: AI chỉ đề xuất, Java quyết định tiền.

## Ngôn ngữ

- Trả lời Thien, viết tài liệu, comment, Javadoc, ADR: **tiếng Việt**.
- **Ngoại lệ: mọi `README.md` viết bằng tiếng Anh** (người đọc portfolio là nhà tuyển dụng). Khi thêm tính năng, cập nhật README liên quan bằng tiếng Anh.
- Tên class, method, biến, endpoint, topic, commit message: **tiếng Anh**. Commit theo Conventional Commits (`feat(payment): ...`, `fix(policy): ...`, `test`, `docs`, `chore`, `refactor`).

## Bản đồ repo

| Đường dẫn | Nội dung |
| --- | --- |
| `services/payment-service` | Java 21, Spring Boot 3.5, cổng 8082. Auto-debit, idempotency, Redis lock, outbox. DB `payment_db` (host 5434) |
| `services/policy-service` | Java 21, cổng 8081. Hợp đồng, lịch kỳ phí, `DuePremiumJob`, hạn mức bồi thường. DB `policy_db` (host 5433) |
| `services/api-gateway` | Spring Cloud Gateway, cổng 8080, `/actuator` ở cổng quản trị 8084. BFF: đăng nhập Keycloak (Authorization Code + PKCE), `TokenRelay`, CSRF, Bearer cho client ngoài, rate limit Redis theo người dùng, trang web nộp/duyệt hồ sơ. Không route tới AI |
| `services/ai-intelligent-service` | Python 3.12, FastAPI, cổng 8083. OCR, Claim RAG + Fraud Score (Cross-sell chưa hiện thực). DB `ai_db` pgvector (host 5435) |
| `contracts/events/*.avsc` | Hợp đồng sự kiện Avro: **nguồn sự thật duy nhất** |
| `contracts/openapi/*.yaml` | OpenAPI 3.1 của từng service |
| `docs/architecture.md`, `docs/database-schema.md`, `docs/adr/` | Thiết kế đã chốt. Đọc ADR liên quan trước khi làm một tính năng |
| `mock-data/` | Dữ liệu **giả lập**: seed SQL, 12 ca bồi thường `golden_cases.json` |
| `tests/e2e` | Test end-to-end (Maven riêng): chạy jar thật của Policy + Payment (2 tiến trình mỗi service) trên Testcontainers; AI là stub HTTP (`E2eAiStub`), Keycloak là `E2eIssuer`. Không import code service, chỉ đọc DB/Kafka |
| `infra/docker/docker-compose.yml` | Postgres x3, Redis, Kafka KRaft, Schema Registry (host **8085**), Kafka UI (8090), Keycloak (host **9000**), Ollama |
| `infra/observability/` | Prometheus (9090), Grafana (3000), kafka-exporter, Jaeger (16686), bật bằng profile `observability`. `prometheus/rules` là cảnh báo, `prometheus/tests` là test của chúng, `grafana/dashboards` là dashboard; mỗi cảnh báo có một mục trong `docs/runbook-alerts.md` (ADR-0018) |
| `infra/security/osv-scanner.toml` | Lỗ hổng thư viện đã xem và tạm chấp nhận, kèm lý do và ngày hết hạn; mã không có ở đây làm `security-ci.yml` đỏ (ADR-0024) |
| `infra/k8s/` | Cụm k3d chạy bốn service, hạ tầng ở `docker-compose.k8s.yml`. `deploy.py`: schema → migration → thay pod; `check.py` kiểm sau triển khai; `scenarios.py` chứng minh không trừ tiền hai lần khi thay pod, quay lui, mất pod trước và sau khi ngân hàng trừ tiền (ADR-0021) |
| `infra/keycloak/insurbank-realm.json` | Realm `insurbank`: client `insurbank-web` (Gateway), `policy-service` (service account), người dùng demo `officer`, `reviewer`; vai trò `claims-submitter`, `claims-approver`, `payments-collector` (thu tay, không gán cho người dùng demo). Secret là placeholder `${...}` lấy từ `.env` |

## Lệnh

```bash
make infra-up                                   # hạ tầng local (cần .env, copy từ .env.example)
make infra-up-obs                               # thêm Prometheus, Grafana, kafka-exporter, Jaeger
make observability-test                         # test rule cảnh báo, kiểm dashboard và runbook (cần Docker)
make contracts-test                             # so hợp đồng sự kiện với origin/main (không cần Docker)
make security-scan                              # quét lỗ hổng thư viện của ba jar và uv.lock (cần Docker, mạng)
make image-smoke SERVICE=payment-service        # build image một service rồi khởi động với hạ tầng thật (cần Docker, project riêng)
make k8s-up k8s-images k8s-deploy k8s-check     # bốn service trên k3d (cần k3d, kubectl; không chạy cùng make infra-up; ~4 GB RAM)
make k8s-scenarios                              # bốn kịch bản về tiền, cần deploy với K8S_OVERLAY=ci (~5,5 GB RAM, ~8 phút)
make k8s-test                                   # test các script Kubernetes, không cần cụm
make web-test                                   # test JavaScript của trang web (Node 22+, không cần Docker)
make web-preview                                # mở trang web với hồ sơ mẫu ở 127.0.0.1:8099, không cần Docker
make web-check                                  # kiểm trang bằng Chromium, chụp mọi trạng thái (nhóm datagen của AI Service)
mvn -B -f services/payment-service/pom.xml test     # unit + ArchUnit, không cần Docker
mvn -B -f services/payment-service/pom.xml verify   # + *IT Testcontainers, cần Docker (CI chạy lệnh này)
mvn -f services/payment-service/pom.xml spring-boot:run -Dspring-boot.run.profiles=local
cd services/ai-intelligent-service && uv sync && uv run pytest && uv run ruff check . && uv run --group datagen mypy src evals
make seed-local                                 # nạp mock data sau khi Flyway đã migrate
make e2e                                        # đóng gói jar Payment + Policy rồi chạy tests/e2e (cần Docker)
mvn -B -f services/api-gateway/pom.xml verify       # KeycloakRealmTest + GatewayBffIT (Keycloak giả, Redis Testcontainers)
```

Chạy demo đủ luồng (Keycloak, 3 service, Gateway, trang web): `docs/demo/README.md`. Chạy ở máy: `infra/README.md`.

## Bất biến kiến trúc (KHÔNG được vi phạm)

1. **Polyglot, tách bạch**: Java và Python không chia sẻ code, chỉ chia sẻ `contracts/`. Không gộp service.
2. **Database-per-Service**: Payment và Policy không đọc DB của nhau, không FK chéo. Tham chiếu chéo là UUID logic, đồng bộ qua sự kiện.
3. **Hexagonal**: phụ thuộc chỉ đi từ ngoài vào trong: `adapter` → `application` → `domain`. `domain` không import Spring/JPA/Kafka/Jackson/Lombok (Python: không FastAPI/Pydantic/LangChain/SQLAlchemy). ArchUnit kiểm tra trong `ArchitectureTest`.
4. **Không gọi hệ thống ngoài trong transaction DB** (ngân hàng, AI, HTTP). Auto-debit = TX1 (PENDING → PROCESSING) → gọi ngân hàng → TX2 (kết quả + outbox + idempotency COMPLETED). Timeout → `UNKNOWN`, **không tự retry lệnh trừ tiền** (ADR-0007).
5. **Không gửi Kafka trực tiếp từ code nghiệp vụ**: ghi `outbox_event` cùng transaction, `OutboxRelay` gửi sau (ADR-0005). Consumer ghi `processed_event` (inbox) cùng transaction với thay đổi nghiệp vụ.
6. **Chống trừ trùng 3 lớp** (ADR-0006): Redis lock chỉ giảm tranh chấp; đúng đắn nằm ở `idempotency_key` + partial unique index `uq_payment_active_per_installment`. Không bỏ lớp nào vì "đã có lớp khác".
7. **AI đề xuất, Java quyết định tiền**: số tiền chi trả cuối cùng do Policy Service (trừ hạn mức, khóa theo `policyId`). Fraud Score tính bằng code, LLM tối đa 10 điểm (ADR-0010).
8. **Chỉ dữ liệu giả lập** được gửi lên Gemini free tier: văn bản luôn qua `pii/masking`, ảnh phải mang nhãn PNG `data_class=SYNTHETIC` (ADR-0016). Không đưa dữ liệu thật vào repo.

## Quy ước dữ liệu (ADR-0008, G1-G7)

- **Flyway** quản lý schema, `ddl-auto: validate`. Migration đã có trên `main` là **bất biến**: muốn đổi thì tạo version mới.
- Payment: `V5`, `V9`, `V10` nằm ở `db/migration-local` (ngân hàng giả lập, chỉ profile `local`/`test`: tài khoản và sổ cái, lệnh ghi có, ngày mở tài khoản). Migration production tiếp theo của Payment là **`V11`** (V6, V7 là index tạo bằng `CONCURRENTLY`, V8 là bảng `disbursement`); không dùng lại V5, V9, V10 vì Flyway gộp hai location nên version không được trùng.
- Policy: chỉ có `db/migration`; V6 là hồ sơ nộp qua web (`claim_submission`), V7 là dấu vân tay hóa đơn (một hóa đơn một lần chi, ADR-0017), V8 là ràng buộc bốn mắt (một người không chi được hồ sơ một mình, ADR-0022), V9 là index cho hàng chờ duyệt. Migration tiếp theo: **`V10`**.
- Migration mới phải chạy được với **bản code liền trước** (lúc thay pod, và sau khi quay lui): bỏ hay đổi tên cột cần hai lần phát hành (ADR-0021).
- Khóa chính **UUIDv7 sinh ở ứng dụng** (qua port `IdGenerator`), không `UUID.randomUUID()`, không `SERIAL`.
- Tiền: `NUMERIC(19,2)` + `currency CHAR(3)`; Java `BigDecimal` (so sánh bằng `compareTo`, không `equals`); Avro `decimal(19,2)`. Không bao giờ `double/float`.
- Thời điểm `TIMESTAMPTZ` / `Instant` (UTC), ngày nghiệp vụ `DATE` / `LocalDate`. Lấy giờ qua `java.time.Clock` được inject, không gọi `Instant.now()` trực tiếp trong domain/application.
- Trạng thái `VARCHAR + CHECK`, không PostgreSQL `ENUM`. Bất biến nghiệp vụ đặt thành `CHECK`/unique index khi có thể.
- Optimistic lock `@Version` cho chuyển trạng thái; `SELECT ... FOR UPDATE` cho số dư; `FOR UPDATE SKIP LOCKED` cho job/relay. Isolation `READ COMMITTED`.
- Không lưu PII thô: `customer_ref` (CIF), `debit_account_ref` (token). Không log số tài khoản, CCCD.

## Quy ước Java

Package gốc `com.insurbank.{payment,policy,gateway}`. Cấu trúc (xem `package-info.java` từng gói):

| Gói | Chứa | Quy ước tên |
| --- | --- | --- |
| `domain.model` | Aggregate, value object, máy trạng thái. Java thuần, bất biến khi có thể (`record`), không setter | `Payment`, `Money`, `PaymentStatus` |
| `domain.event`, `domain.exception` | Sự kiện miền, lỗi nghiệp vụ (unchecked) | `PaymentSucceeded`, `InvalidPaymentTransitionException` |
| `application.port.in` | Interface use case | `ExecuteAutoDebitUseCase` |
| `application.port.out` | Interface ra ngoài | `PaymentPersistencePort`, `CoreBankPort`, `OutboxPort`, `IdGenerator` |
| `application.command` | Input use case (`record`, tự validate trong constructor) | `ExecuteAutoDebitCommand` |
| `application.service` | Hiện thực use case, ranh giới `@Transactional` | `ExecuteAutoDebitService` |
| `adapter.in.web` | Controller, DTO request/response (`record` + Bean Validation) | `PaymentController`, `CreatePaymentRequest` |
| `adapter.in.messaging` | Kafka consumer (gọi use case, không chứa logic) | `PremiumDueConsumer` |
| `adapter.out.persistence` | JPA entity, Spring Data repo, mapper, adapter hiện thực port | `PaymentJpaEntity`, `PaymentJpaRepository`, `PaymentPersistenceMapper`, `PaymentPersistenceAdapter` |
| `adapter.out.bank`, `adapter.out.ai` | Client hệ thống ngoài (timeout + circuit breaker Resilience4j) | `MockCoreBankAdapter` |
| `infrastructure.*` | Cơ chế kỹ thuật dùng chung: idempotency, lock, outbox relay, error, security, observability | `OutboxRelay`, `ProblemDetailsHandler` |
| `config` | Nơi duy nhất nối port với adapter | `PaymentConfig` |

- **Self-invocation**: gọi method `@Transactional` trong cùng class sẽ KHÔNG mở transaction. Hai transaction ngắn dùng `TransactionTemplate` hoặc tách bean.
- Constructor injection (`final` field), không `@Autowired` trên field. Không Lombok trong `domain`.
- Lỗi HTTP theo RFC 9457 `ProblemDetail` (`type` = `https://insurbank.dev/problems/<ma-loi>`), không lộ stack trace hay SQL.
- Endpoint thay đổi tiền **bắt buộc** header `Idempotency-Key`; `client_id` lấy từ JWT (`azp`/`sub`), không tin header client. Ngoại lệ duy nhất: `POST /v1/disbursements/{id}/retry`, id của lệnh thất bại đã là khóa (ADR-0023).
- Kafka: key = `policyId`; header `event_id`, `traceparent`, `correlation_id`; consumer `enable-auto-commit: false`. Listener chạy luồng thường, không luồng ảo (`KafkaConsumerConfig`): trên Java 21 luồng ảo bị ghim trong Kafka client có thể làm đứng cả pod.
- `KafkaConsumerConfig` chỉ được có **một** bean `ContainerCustomizer`: Spring Boot lấy bằng `getIfUnique()`, thêm bean thứ hai thì nó bỏ qua cả hai và listener quay lại luồng ảo. Muốn thêm tùy chỉnh thì sửa bean `listenerContainerCustomizer`.
- Đổi tên hoặc bỏ một số liệu, hay một giá trị nhãn mà rule lọc theo, thì sửa rule và dashboard ở `infra/observability` cùng PR (`MonitoringContractIT` kiểm; AI Service: `test_monitoring_contract.py`). Dùng số liệu có tiền tố mới thì thêm vào `OWNERS` trong `infra/observability/check.py` và `OWNED_PREFIXES` của test tương ứng. Nhãn chỉ nhận giá trị từ tập đóng, không có định danh khách hàng, hợp đồng, claim, hóa đơn.
- Topic mới phải có trong `kafka-init` của Compose; vòng lặp ở đó tự tạo kèm `.DLT`. Thêm cả vào `TOPICS` của `contracts/register.py` (`make contracts-test` kiểm).
- Thêm biến bắt buộc để một service khởi động thì thêm vào `infra/docker/docker-compose.smoke.yml` và `infra/k8s/base/` cùng PR (bí mật thì thêm ở `secrets()` trong `infra/k8s/deploy.py`); job `image` trong CI của service đó và `k8s-ci.yml` kiểm.
- Job `@Scheduled`: mỗi job một luồng thường, bean `taskScheduler` + `spring.task.scheduling.pool.size`. Thêm job thì tăng pool (`SchedulerPoolSizeTest` kiểm). Không bỏ bean này: scheduler mặc định khi bật luồng ảo chạy mọi job `fixedDelay` trên một luồng, một job chờ AI/ngân hàng là outbox đứng.
- Log: SLF4J, có `correlation_id` trong MDC, không `System.out`, không log PII.
- Lần vết (ADR-0025): chỗ mới giao việc qua DB phải lưu `traceparent` cạnh việc, cùng transaction, và người nhặt việc nối tiếp bằng `Traces.resume`; quên thì vết đứt mà không có gì báo. Thẻ mới phải khai trong `AllowlistedSpanExporter.ALLOWED_TAGS`, không thì bị bỏ; không thẻ nào là số tài khoản, `customer_ref`, số tiền, số hóa đơn hay thông điệp lỗi. Code chỉ gọi thư viện qua `Traces`; chỗ Spring tự gọi (Kafka listener, HTTP, job) do `TracingHandlerGuard` bọc, không bỏ bean này: lỗi lần vết lọt ra ở consumer là mất sự kiện tiền. Không khai `management.otlp.tracing.endpoint` trong `application.yml`, kể cả giá trị rỗng: Spring Boot bật bộ gửi khi thuộc tính tồn tại.
- Cập nhật `contracts/openapi/<service>.yaml` cùng PR khi thêm/sửa endpoint.
- Phiên bản ghim trong `pom.xml` lặp ở nhiều service: đổi ở một nơi thì đổi ở mọi service có khai báo nó. Bắt đầu dùng một tính năng có tên trong `infra/security/osv-scanner.toml` (SSE, WebSocket, XSLT, `@ModelAttribute`, `EndpointRequest`...) thì xóa mục đó. Không nâng Avro mà thiếu khai báo gói tin cậy: consumer sẽ đẩy mọi sự kiện vào DLT (ADR-0024).

## Quy ước test

- `*Test`: unit test, JUnit 5 + AssertJ (+ Mockito cho port), **không** khởi động Spring, không Docker. Chạy ở `mvn test` và hook Stop.
- `*IT`: integration test với Testcontainers (`@ServiceConnection`, PostgreSQL 16, Kafka), chạy bằng failsafe ở `mvn verify` và CI.
- `tests/e2e`: kịch bản xuyên service (thu bình thường, thu lại sau thiếu số dư, mất phản hồi ngân hàng → đối soát, chi bồi thường, chi lại khoản thất bại, hồ sơ nộp qua web H1/H5, một kỳ phí và một khoản chi là một vết trên Jaeger). Đổi luồng thu phí hay hồ sơ, hợp đồng Avro, client AI/Payment hay cấu hình Kafka thì chạy `make e2e`. Rút ngắn thời gian bằng tham số dòng lệnh, không sửa code service vì test.
- Mỗi bất biến tiền phải có test chứng minh, đặc biệt **test đồng thời** (VD 50 luồng cùng trừ một kỳ phí → đúng 1 payment `SUCCEEDED`, số dư trừ đúng một lần).
- Tên test mô tả hành vi: `shouldRejectSecondActivePaymentForSameInstallment`. Có thể thêm `@DisplayName` tiếng Việt.
- Python: `pytest`, marker `integration` (Docker) và `evals` (LLM thật) bị loại khỏi lần chạy mặc định.

## Quy ước Avro / sự kiện

- Sửa `.avsc` = sửa hợp đồng, phải tương thích **hai chiều** (ADR-0019): field mới **phải có `default`** và nằm ở cuối, không đổi thứ tự field, không xóa hay đổi tên field bắt buộc, không đổi kiểu field cũ (kể cả `scale`), không bỏ `default`, không đổi namespace `com.insurbank.events.v1`. Thay đổi phá vỡ → schema/topic `.v2`. Luật nằm ở `contracts/check.py`, hook và CI dùng chung.
- Mọi sự kiện có `eventId` (= `outbox_event.id`) và `occurredAt`. Tiền là `decimal(19,2)`.
- Producer và consumer của một thay đổi hợp đồng đi cùng một PR.
- Producer ghi bằng schema của chính nó (ADR-0020): giữ `use.latest.version: false` cùng `avro.remove.java.properties: true`, thiếu một trong hai là chi sai tiền hoặc không gửi được. Test đăng ký schema từ `.avsc` (`EventContracts`), không từ `getClassSchema()`.

## Quy trình làm việc

1. Đọc ADR + migration + `package-info.java` liên quan. Nếu yêu cầu mâu thuẫn ADR, **dừng và hỏi Thien**, đừng tự đổi kiến trúc.
2. Nhánh `feat/<service>-<mo-ta>` (hoặc `fix/`, `chore/`), không commit thẳng `main`.
3. Viết từ trong ra ngoài: domain + unit test → application service + port → adapter → IT.
4. `mvn test` / `uv run pytest` xanh trước khi commit; PR phải có CI xanh. PR mô tả: làm gì, vì sao, cách kiểm chứng, **ghi chú phỏng vấn** (1-3 câu hỏi người phỏng vấn có thể hỏi và câu trả lời).
5. Câu hỏi còn mở (đừng tự quyết): **Q1** MANUAL_API có được thu kỳ đang `COLLECTING` không. Mặc định hiện tại: không (Thien giữ mặc định 04/12; hiện thực ở ADR-0013).

## Tự động hóa Claude Code (`.claude/`)

- **Hooks** (`.claude/settings.json`, script Python trong `.claude/hooks/`, chạy qua `uv run`):
  - `guard.py` (PreToolUse): chặn sửa migration đã có trên `main`, ghi file bí mật hoặc `target/`, push thẳng/force lên `main`, `flyway clean`, xóa volume.
  - `post_edit.py` (PostToolUse): ruff cho Python; quét quy ước Java/SQL/Avro; kiểm tra tương thích hai chiều của `.avsc` so với `main`.
  - `stop_verify.py` (Stop): `mvn test` / ruff + mypy + pytest cho service đã sửa; lỗi thì Claude phải sửa tiếp (tối đa 3 vòng). Tắt tạm: `INSURBANK_SKIP_VERIFY=1`.
- **Skills**: `/implement-service <service> <use-case>`, `/audit-security [service|diff]`.
- **MCP** (`.mcp.json`): `context7` (tài liệu thư viện cập nhật, VD Spring Boot 3.5, Spring Kafka), `payment-db` / `policy-db` (Postgres local, **chỉ đọc**, cần `make infra-up`).

## Lưu ý môi trường

- Thien dùng Windows (CMD/PowerShell). Lệnh hướng dẫn cho Thien nên có bản Windows (VD `robocopy` thay `cp`). Claude Code trên Windows chạy hook qua Git Bash; cần `uv`, JDK 21, Maven 3.9+ trên PATH.
- Môi trường Claude Code cloud **không có Docker** và có thể chặn `packages.confluent.io` (nơi có `kafka-avro-serializer`): khi đó hook Stop chỉ cảnh báo, kiểm chứng cuối cùng là CI trên GitHub Actions.
