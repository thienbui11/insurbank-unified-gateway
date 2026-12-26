# Kế hoạch triển khai: bốn service trên k3d, hạ tầng ở Docker Compose

> **Cho agent thực thi:** BẮT BUỘC dùng sub-skill `superpowers:subagent-driven-development` hoặc `superpowers:executing-plans` để làm từng task. Các bước dùng checkbox (`- [ ]`).

**Mục tiêu:** một lệnh triển khai bốn service lên Kubernetes theo đúng thứ tự, và CI chứng minh cập nhật, quay lui hay mất pod không trừ tiền hai lần, không mất sự kiện.

**Kiến trúc:** cụm k3d một node nằm chung mạng Docker với hạ tầng Compose; pod gọi hạ tầng qua Service không selector. `deploy.py` đăng ký schema, chạy migration bằng Job, rồi mới thay pod. `check.py` kiểm đường mạng và quyền, `scenarios.py` chạy ba kịch bản về tiền.

**Công nghệ:** k3d 5.8.3, k3s `v1.35.2-k3s1`, Kustomize có sẵn trong `kubectl`, Python 3.12 thư viện chuẩn, Spring Boot 3.5, GNU Make, GitHub Actions. Không thêm thư viện.

**Trạng thái:** Thien duyệt kế hoạch này ngày 25/12/2026, làm native.

**Thiết kế (duyệt 25/12/2026):** [2026-12-25-kubernetes-k3d-design.md](2026-12-25-kubernetes-k3d-design.md).

**Chia PR:** PR 1 = Task 1 đến 9, nhánh `chore/k8s-k3d`. PR 2 = Task 10 đến 13, nhánh mới `chore/k8s-money-scenarios` tách từ `main` sau khi PR 1 vào `main`.

## Ràng buộc chung

- Không sửa migration đã có trên `main`, `.avsc`, code nghiệp vụ hay API. Code Java mới chỉ gồm hai lớp `MigrateDatabase`; cấu hình sửa duy nhất là route của Gateway (Task 4).
- Mọi lệnh `kubectl` có `--context k3d-insurbank`. Không đổi context mặc định của Thien.
- Project Compose riêng `insurbank-k8s`, dữ liệu trong bộ nhớ. Không đụng project, volume hay container khác. Không `down -v`.
- Mật khẩu lấy từ `.env.example` (mặc định của `K8S_ENV_FILE`). Không đọc `.env`. Không in secret ra màn hình hay log.
- Script chỉ dùng thư viện chuẩn; ghi file và in ra bằng UTF-8, chạy được trên Windows và Linux.
- Docstring, comment, ADR, thông báo lỗi: tiếng Việt. README và commit message: tiếng Anh.
- Máy của Thien ít RAM: chỉ dựng overlay `dev`, không chạy cùng lúc với Maven hay build image. Ngày 26/12/2026 Thien cho phép dựng overlay `ci` để chạy kịch bản, với Gateway và AI tắt.
- Commit theo Conventional Commits, kết thúc bằng dòng `Co-Authored-By` của phiên. Duyệt kế hoạch này là cho phép commit ở máy. **Push và mở PR phải hỏi Thien riêng.**

**Cần tải về máy Thien (Task 1), tổng khoảng 117 MB:**

| Image | Nguồn | Dung lượng |
| --- | --- | --- |
| `rancher/k3s:v1.35.2-k3s1` | Docker Hub | 84 MB |
| `rancher/mirrored-coredns-coredns:1.14.1` | Docker Hub, k3s tự tải | 23 MB |
| `ghcr.io/k3d-io/k3d-tools:5.8.3` | GitHub, k3d tự tải | 10 MB |
| `rancher/mirrored-pause:3.6` | Docker Hub, k3s tự tải | dưới 1 MB |

## Trọng tâm review

1. **Context sai:** máy đang trỏ `kubectl` sang cụm khác thì script không được đụng tới cụm đó (Task 1).
2. **`.env` kiểu Windows** (xuống dòng `CRLF`, giá trị có dấu `=`): secret không được dính ký tự thừa, nếu không service báo sai mật khẩu mà không rõ vì sao (Task 7).
3. **Migration hỏng:** phải dừng trước khi thay pod, in log của Job, và lần triển khai sau chạy lại được dù Job cũ còn đó (Task 7).
4. **Container hạ tầng khởi động lại và đổi IP:** chạy lại `make k8s-deploy` là đủ (Task 7).
5. **Kịch bản xanh giả:** pod chết khi không còn lệnh trừ tiền nào đang chạy, hay cập nhật xong trước khi có kỳ phí nào, thì phải đỏ chứ không được xanh (Task 11, 12).

## Điểm bổ sung so với thiết kế

| Điểm | Lý do |
| --- | --- |
| Thêm thư mục `platform/` (namespace, Service của hạ tầng, NetworkPolicy) tách khỏi `base/` | Job migration cần những thứ này trước khi có Deployment |
| Ba kịch bản về tiền nằm ở `scenarios.py`, `check.py` chỉ kiểm nhanh | Kiểm nhanh chạy sau mỗi lần triển khai, kịch bản mất nhiều phút |
| Gateway chỉ chuyển tiếp `/api/*/v1/**` thay vì chặn `/api/*/actuator/**` | Mọi API đều nằm dưới `/v1`. Liệt kê cái được phép thì không phải đoán hết các cách viết lách đường dẫn |

---

# PR 1: chạy được

### Task 1: cụm và đường nối tới hạ tầng

Làm đầu tiên vì đây là rủi ro lớn nhất của phương án A. Bước 5 hỏng thì dừng và báo Thien.

**File:**
- Tạo: `infra/k8s/k3d.yaml`, `infra/docker/docker-compose.k8s.yml`, `infra/k8s/platform/{kustomization,namespace,infra}.yaml`, `infra/k8s/cluster.py`
- Test: `infra/k8s/test_k8s.py`
- Sửa: `Makefile`; xóa `infra/k8s/base/.gitkeep`, `infra/k8s/overlays/dev/.gitkeep` khi thư mục có file

**Giao diện tạo ra (`cluster.py`):**

```python
NAMESPACE = "insurbank"; CONTEXT = "k3d-insurbank"; NODE = "k3d-insurbank-server-0"
def kubectl(*args: str, stdin: str | None = None) -> str     # luôn thêm --context, lỗi thì ném ClusterError kèm stderr
def compose(*args: str, stdin: str | None = None) -> str     # project insurbank-k8s
def psql(db: str, sql: str) -> list[list[str]]               # db là "payment-db" | "policy-db" | "ai-db"
def endpoint_slice(service: dict, ip: str) -> dict           # service: JSON của kubectl get svc
def connect_infra() -> None                                  # áp EndpointSlice cho mọi Service nhãn insurbank.dev/external=true
```

- [ ] **Bước 1: test.** `endpoint_slice` của Service `keycloak` (cổng `http` 9000, `targetPort` 8080) với IP `172.30.0.5` trả `addressType` `IPv4`, nhãn `kubernetes.io/service-name: keycloak`, cổng `{"name": "http", "port": 8080}`, một endpoint. `kubectl("get", "pods")` với `subprocess.run` bị thay: tham số thứ hai và ba là `--context`, `k3d-insurbank`. Chạy `python -m unittest discover -s infra/k8s`. Mong đợi: đỏ, chưa có `cluster`.
- [ ] **Bước 2: `cluster.py`** đủ cho test xanh.
- [ ] **Bước 3: hạ tầng.** `docker-compose.k8s.yml` theo mẫu `docker-compose.smoke.yml`: ba DB, `redis`, `kafka` bỏ `ports` và `volumes`, dữ liệu ở `tmpfs`; ghi `!reset` thẳng ở từng service. Giữ cổng 8085 của Registry và 9000 của Keycloak. `KC_HOSTNAME: http://keycloak.localhost:9000`.
- [ ] **Bước 4: cụm.** `k3d.yaml`: `apiVersion: k3d.io/v1alpha5`, tên `insurbank`, 1 server, network `insurbank-k8s_default`, cổng `127.0.0.1:8080:30080` ở `server:0`, `disableLoadbalancer: true`, `switchCurrentContext: false`, `--disable` cho `traefik`, `servicelb`, `metrics-server`, `local-storage`. `platform/infra.yaml`: bảy Service không selector (`policy-db`, `payment-db`, `ai-db` 5432; `redis` 6379; `kafka` 29092; `schema-registry` 8081; `keycloak` 9000 → 8080 với `clusterIP: 10.43.0.90`). Make:

| Lệnh | Việc |
| --- | --- |
| `k8s-up` | `up -d --wait` bảy thành phần, chạy `kafka-init` một lần, tạo cụm nếu chưa có |
| `k8s-down` | Xóa cụm `insurbank`, rồi `down` project `insurbank-k8s` |

- [ ] **Bước 5: chứng minh đường nối.** `make k8s-up`, áp `platform/`, `connect_infra()`. Nạp image Gateway đã có trên máy (`insurbank-smoke-api-gateway`) vào cụm và chạy tạm một pod với `hostAliases` `keycloak.localhost` → `10.43.0.90`, `JWT_ISSUER_URI` trỏ địa chỉ đó, `REDIS_HOST=redis`. Image này còn dùng `USER app` nên pod tạm phải đặt `runAsUser: 10001`. Gateway đọc cấu hình Keycloak lúc khởi động và thoát nếu không gọi được, nên mong đợi: `/actuator/health` là `UP`. Trong pod đó, `nc -z` tới `payment-db 5432` và `kafka 29092` thành công. Mở `http://keycloak.localhost:9000/realms/insurbank` bằng trình duyệt trên máy: thấy JSON có tên realm.
- [ ] **Bước 6:** ghi RAM của node và hạ tầng (`docker stats --no-stream`) vào sổ. Xóa pod tạm. Commit `feat(k8s): add a k3d cluster that reaches the Compose infrastructure`.

### Task 2: image chạy bằng UID số

**File:** sửa bốn `services/*/Dockerfile`; test ở `infra/k8s/test_k8s.py`.

- [ ] **Bước 1: test** đọc bốn Dockerfile, dòng `USER` cuối phải là số khác 0. Mong đợi: đỏ ở cả bốn.
- [ ] **Bước 2:** Java: `addgroup -S -g 10001 app && adduser -S -u 10001 -G app app`, `USER 10001`. AI: chỉ đổi `USER app` thành `USER 10001`.
- [ ] **Bước 3:** chạy `make image-smoke` lần lượt cho bốn service. Mong đợi: mã 0 cả bốn; `docker image inspect` cho `Config.User` là `10001`.
- [ ] **Bước 4: commit** `build: run service images as a numeric non-root user`.

### Task 3: migration chạy riêng rồi thoát

**File:**
- Tạo: `services/payment-service/src/main/java/com/insurbank/payment/config/MigrateDatabase.java`, `services/policy-service/src/main/java/com/insurbank/policy/config/MigrateDatabase.java`
- Test: `MigrateDatabaseIT` ở gói `config` của mỗi service

**Giao diện tạo ra:** `public static void main(String[] args)`; trong image chạy bằng `java -cp "BOOT-INF/classes:BOOT-INF/lib/*" com.insurbank.payment.config.MigrateDatabase`.

- [ ] **Bước 1: test.** Một `PostgreSQLContainer` mới, không dùng `AbstractPaymentIT` vì nó đã migrate. Hai ca:
  - `shouldMigrateEmptyDatabaseAndExit`: gọi `main` với tham số dòng lệnh cho datasource (Payment thêm `--spring.profiles.active=local`). `main` trả về, `flyway_schema_history` không có dòng lỗi, version cao nhất là 10 (Payment) hoặc 7 (Policy). Gọi lần hai: không lỗi, số dòng giữ nguyên.
  - `shouldFailWhenDatabaseIsUnreachable`: cổng không ai nghe thì `main` ném lỗi, để Job báo thất bại.
- [ ] **Bước 2: chạy**, mong đợi đỏ vì chưa có lớp.
- [ ] **Bước 3: hiện thực** bằng `SpringApplicationBuilder(MigrateDatabase.class)`, `WebApplicationType.NONE`, `@ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})`, đóng context ngay sau `run`. Không gắn `@Configuration`: component scan của ứng dụng sẽ nạp nhầm nó. Javadoc ghi vì sao migration tách khỏi lúc khởi động.
- [ ] **Bước 4:** `mvn -B -f services/<service>/pom.xml verify` lần lượt hai service. Mong đợi: xanh, số test cũ không giảm (Payment 153 unit và 69 IT, Policy 268 và 69).
- [ ] **Bước 5: commit** `feat: add a run-once database migration entry point`.

### Task 4: Gateway chỉ chuyển tiếp API

**File:** sửa `services/api-gateway/src/main/resources/application.yml`; test ở `GatewayBffIT`.

- [ ] **Bước 1: test tái hiện** `shouldNotRouteServiceActuatorToLoggedInUsers`: token hợp lệ, gọi `/api/payment/actuator/prometheus`, `/api/policy/actuator/prometheus`, `/api/payment//actuator/prometheus`, `/api/payment/v1/../actuator/prometheus`, `/api/payment/%61ctuator/prometheus`. Mong đợi của test: không cái nào trả 200, `PAYMENT.received()` và `POLICY.received()` rỗng.
- [ ] **Bước 2: chạy** `mvn -B -f services/api-gateway/pom.xml verify -Dit.test=GatewayBffIT`. Nếu **đỏ** thì lỗ hổng có thật: ghi đường dẫn nào lọt. Nếu **xanh** thì nghi ngờ trong thiết kế sai: giữ test, bỏ bước 3, báo Thien.
- [ ] **Bước 3: sửa** `Path=/api/policy/**` thành `Path=/api/policy/v1/**`, `Path=/api/payment/**` thành `Path=/api/payment/v1/**`. Chạy lại cả lớp test, mong đợi xanh hết.
- [ ] **Bước 4: commit** `fix(gateway): route only versioned APIs to the services`.

### Task 5: đăng ký schema

**File:** tạo `contracts/register.py`, `contracts/test_register.py`; sửa `contracts/README.md`.

**Giao diện tạo ra:**

```python
TOPICS: dict[str, str]      # topic -> tên file .avsc, 4 dòng như E2eEnvironment.CONTRACTS
def register(registry_url: str, events_dir: Path) -> list[tuple[str, int]]    # (subject, schema id), 8 dòng
# CLI: python contracts/register.py --registry http://localhost:8085 ; mã 1 khi có lỗi
```

- [ ] **Bước 1: test** với `http.server` giả làm Registry:
  - gửi đúng 8 subject `<topic>-value` và `<topic>.DLT-value`, thân là `{"schema": <nội dung file>}`;
  - Registry trả 409 thì dừng, thông báo có tên subject và nội dung lỗi, mã 1;
  - không kết nối được thì mã 1, không in stack trace;
  - `TOPICS` khớp với mọi file trong `contracts/events` và với danh sách topic của `kafka-init` trong `docker-compose.yml`. Thêm sự kiện mà quên một nơi là đỏ.
- [ ] **Bước 2: hiện thực**, `make contracts-test` xanh (37 test cũ cùng test mới).
- [ ] **Bước 3: thử với Registry thật** của Task 1: chạy hai lần. Mong đợi: mỗi subject có đúng một version sau cả hai lần.
- [ ] **Bước 4: commit** `feat(contracts): register event schemas as a deployment step`.

### Task 6: manifest

**File:** tạo `infra/k8s/base/{kustomization,policy-service,payment-service,api-gateway,ai-intelligent-service}.yaml`, `infra/k8s/jobs/{kustomization,migrate}.yaml`, `infra/k8s/overlays/{dev,ci}/kustomization.yaml`, `infra/k8s/platform/network-policies.yaml`, `mock-data/kustomization.yaml` (ConfigMap `price-reference`), `mock-data/policy-rules/kustomization.yaml` (ConfigMap `policy-rules`).

**Chung cho bốn Deployment:**

- `imagePullPolicy: Never`, image `insurbank/<service>:unset` (deploy.py thay `unset` bằng tag thật).
- `maxSurge: 1`, `maxUnavailable: 0`, `enableServiceLinks: false`, `automountServiceAccountToken: false`.
- `runAsNonRoot: true` (không đặt `runAsUser`, để kiểm đúng UID trong image), seccomp `RuntimeDefault`, bỏ mọi capability, `allowPrivilegeEscalation: false`, ổ đĩa chỉ đọc, `emptyDir` ở `/tmp`.
- `preStop.sleep.seconds: 5`, `terminationGracePeriodSeconds: 60`.
- `startupProbe` mỗi 2 giây tối đa 90 lần; `readinessProbe` mỗi 5 giây; `livenessProbe` mỗi 10 giây.
- `hostAliases`: `10.43.0.90` → `keycloak.localhost`.

| Service | Cổng, probe | RAM yêu cầu / tối đa | Biến và tham số riêng |
| --- | --- | --- | --- |
| Payment | 8082, `/actuator/health/{readiness,liveness}` | 512 / 768 Mi | Profile `local`; `SPRING_FLYWAY_ENABLED=false`; tham số `--spring.kafka.producer.properties.auto.register.schemas=false`, `--logging.level.com.insurbank=INFO` |
| Policy | 8081, như trên | 512 / 768 Mi | `SPRING_FLYWAY_ENABLED=false`; `AI_SERVICE_URL`, `PAYMENT_SERVICE_URL`, `SERVICE_TOKEN_URI` |
| Gateway | 8080 qua NodePort 30080, probe ở 8084 | 256 / 512 Mi | `POLICY_SERVICE_URL`, `PAYMENT_SERVICE_URL`; Service không khai cổng 8084 |
| AI | 8083, `/health` | 256 / 512 Mi | `VISION_PROVIDER` và `CHAT_PROVIDER` là `ollama`, `GEMINI_API_KEY` rỗng, bảng giá mount ở `/config` |

**Job:** `policy-migrate`, `payment-migrate`, `ai-migrate` (initContainer `alembic upgrade head`, container chính nạp điều khoản từ ConfigMap). `backoffLimit: 0`, `restartPolicy: Never`, nhãn `app.kubernetes.io/component: migration`, cùng securityContext.

**Overlay:** `dev` giữ 1 pod mỗi service. `ci` đặt Payment và Policy 2 pod, thêm tham số rút ngắn thời gian của `E2eEnvironment` (`due-premium-job` 1 giây, `retry-interval` 5 giây, `reconciliation` 1 giây và `min-age` 3 giây) và `--insurbank.reconciliation.not-found-grace=5s`.

**NetworkPolicy:** chặn mọi chiều vào, rồi mở đúng bảng ở mục 5.2 của thiết kế.

- [ ] **Bước 1:** viết manifest. `kubectl kustomize` cho `platform`, `jobs`, hai overlay chạy được. Đọc kết quả: 4 Deployment, 4 Service, tên ConfigMap có hậu tố hash và Deployment trỏ đúng tên đó.
- [ ] **Bước 2:** áp với `--dry-run=server` lên cụm của Task 1. Mong đợi: không có cảnh báo Pod Security.
- [ ] **Bước 3: commit** `feat(k8s): add manifests for the four services`.

### Task 7: triển khai theo thứ tự

**File:** tạo `infra/k8s/deploy.py`; test ở `infra/k8s/test_k8s.py`; sửa `Makefile` (`k8s-images`, `k8s-deploy`, `k8s-logs`; biến `K8S_ENV_FILE ?= .env.example`, `K8S_OVERLAY ?= dev`).

**Giao diện tạo ra:**

```python
def read_env(text: str) -> dict[str, str]
def secrets(env: dict[str, str]) -> list[dict]              # một Secret mỗi service
def with_tags(manifest: str, tags: dict[str, str]) -> str   # còn sót ":unset" thì ném lỗi
def job_state(job: dict) -> str                             # "running" | "complete" | "failed"
# CLI: python infra/k8s/deploy.py --overlay ci --env-file .env.example
```

| Secret | Giá trị |
| --- | --- |
| `payment-service` | `PAYMENT_DB_PASSWORD`, `REDIS_PASSWORD` |
| `policy-service` | `DB_PASSWORD`, `POLICY_SERVICE_CLIENT_SECRET` |
| `api-gateway` | `REDIS_PASSWORD`, `GATEWAY_CLIENT_SECRET` |
| `ai-intelligent-service` | `DATABASE_URL` (mật khẩu được mã hóa phần trăm) |

- [ ] **Bước 1: test:** `read_env` với `CRLF`, dòng comment, giá trị có `=`; `secrets` thiếu một biến thì lỗi nêu tên biến, không nêu giá trị; `with_tags` thay đúng và báo khi còn `:unset`; `job_state` cho ba trạng thái. Mong đợi: đỏ, rồi hiện thực cho xanh.
- [ ] **Bước 2: image.** `k8s-images` build bốn image bằng một target mẫu `k8s-image-%` để CI chạy song song (`make -j4`), có `--provenance=false`, tag `insurbank/<service>:build`. `deploy.py` lấy 12 ký tự đầu của ID image làm tag, chỉ nạp vào cụm image chưa có (`k3d image import -m direct`).
- [ ] **Bước 3: thứ tự** trong `main`, dừng ở bước lỗi đầu tiên:
  1. áp `platform/`, Secret, `connect_infra()`;
  2. `contracts/register.py`;
  3. xóa Job cũ theo nhãn, áp `jobs/`, chờ cả ba xong; Job `failed` thì in log và thoát mã 1;
  4. áp overlay, `rollout status` từng Deployment, tối đa 5 phút; quá hạn thì in trạng thái và log của pod chưa sẵn sàng, thoát mã 1.
- [ ] **Bước 4: chạy thật** `make k8s-images`, `make k8s-deploy` ở overlay `dev`. Mong đợi: bốn Deployment sẵn sàng. Chạy lại lần hai: không pod nào bị thay.
- [ ] **Bước 5: phá thử**, ghi kết quả vào sổ:
  - đổi mật khẩu trong một bản sao của `.env.example`: Job migration thất bại, in log, pod đang chạy giữ nguyên;
  - `docker compose restart payment-db redis` rồi `make k8s-deploy`: hệ thống khỏe lại. DB ở `tmpfs` mất dữ liệu khi khởi động lại, nên Job migration phải chạy lại được từ đầu.
- [ ] **Bước 6: commit** `feat(k8s): deploy in order: schemas, migrations, rollout`.

### Task 8: kiểm nhanh sau khi triển khai

**File:** tạo `infra/k8s/check.py`; sửa `Makefile` (`k8s-check`).

- [ ] **Bước 1: hiện thực**, mỗi mục in một dòng đạt hoặc hỏng, có mục hỏng thì mã 1:

| Mục | Mong đợi |
| --- | --- |
| Token `policy-service` từ Keycloak, gọi `GET :8080/api/payment/v1/accounts/ACCTKN-K8S-CHECK/behavior-features?asOf=2026-12-25` | 404 với mã `ACCOUNT_NOT_FOUND`: câu trả lời của chính Payment |
| Cùng lời gọi, không có token | 401 |
| `id -u` trong mọi pod | `10001` |
| Registry | 8 subject, mỗi subject 1 version |
| `ai-db` | Có điều khoản trong `policy_chunks` |
| Pod Policy gọi AI 8083 | Được |
| Pod Policy gọi IP của pod Gateway ở 8084; pod AI gọi Payment 8082 | Hết giờ sau 3 giây |

- [ ] **Bước 2: chạy**, mong đợi đạt hết.
- [ ] **Bước 3: phá thử**, mỗi thứ một lần, ghi kết quả vào sổ rồi trả lại:
  - xóa NetworkPolicy: hai mục cuối hỏng;
  - image Payment dựng từ Dockerfile `USER app`: pod không chạy, `deploy.py` báo lỗi có chữ `non-numeric user`;
  - bỏ bước đăng ký schema trên Registry trống: mục Registry hỏng, và một kỳ phí thêm tay nằm lại ở outbox của Policy.
- [ ] **Bước 4: commit** `test(k8s): check access, identity and network policies after a deploy`.

### Task 9: CI và tài liệu

**File:** tạo `.github/workflows/k8s-ci.yml`, `docs/adr/0021-stateless-services-on-kubernetes.md`; sửa `docs/adr/README.md`, `infra/k8s/README.md`, `README.md`, `CLAUDE.md`, `docs/architecture.md` nếu có đoạn về triển khai.

- [ ] **Bước 1: workflow.** Chạy khi PR hoặc push vào `main` sửa `infra/k8s/**`, `infra/docker/**`, `infra/keycloak/**`, `contracts/events/**`, `contracts/register.py`, `services/*/Dockerfile`, `services/*/src/main/resources/**`, `services/ai-intelligent-service/alembic/**`, `mock-data/policy-rules/**`, `mock-data/price_reference.csv`, `.env.example`, `Makefile`, chính nó. Các bước: cài `k3d` 5.8.3 và `kubectl` 1.35.2 từ trang phát hành chính thức, kiểm SHA-256 ghi sẵn trong workflow; `python -m unittest discover -s infra/k8s`; `make k8s-up`; `make -j4 k8s-images`; `make k8s-deploy K8S_OVERLAY=ci`; `make k8s-check`; in `df -h` và `free -m`; hỏng thì `make k8s-logs`. Job 35 phút, tổng các bước chính 30 phút.
- [ ] **Bước 2: ADR-0021** gồm bốn quyết định: hạ tầng ngoài cụm; schema và migration là bước riêng trước khi thay pod, migration phải chạy được với bản code liền trước; không HPA; Gateway một pod. Mỗi quyết định có lý do và điều sẽ khiến đổi ý.
- [ ] **Bước 3: README** (tiếng Anh): cách chạy, sơ đồ, bảng quyết định, phần chưa làm cho production (PDB, chặn chiều ra, TLS, quản lý secret, phiên Gateway ở Redis). `CLAUDE.md`: bản đồ repo, lệnh, ADR; dòng về biến bắt buộc thêm `infra/k8s/base`; quy tắc migration tương thích bản liền trước.
- [ ] **Bước 4: commit** `ci: deploy to k3d on every infrastructure change` và `docs(k8s): document the cluster and its decisions`.

Chỉ PR thật mới chứng minh được workflow và overlay `ci`. Sau khi Thien cho phép push, đọc kết quả, thời gian, RAM và ổ đĩa của lần chạy đầu rồi ghi vào mô tả PR.

---

# PR 2: chứng minh

### Task 10: tạo tải và kiểm bất biến

**File:** tạo `infra/k8s/scenarios.py`; test ở `infra/k8s/test_scenarios.py`; sửa `Makefile` (`k8s-scenarios`).

**Giao diện tạo ra:**

```python
PREMIUM = 500_000; OPENING = 5_000_000
def seed(run: str, count: int) -> None         # tài khoản trước, rồi hợp đồng và kỳ phí đến hạn hôm nay
class Load:                                    # with Load(run) as load: thêm một kỳ mỗi giây tới khi thoát
    seeded: int
def wait_settled(run: str, expected: int, timeout_s: int) -> None
def violations(run: str, expected: int) -> list[str]    # rỗng là đạt
```

`run` là tiền tố của `account_ref` và `policy_number`, để mỗi kịch bản chỉ đếm dữ liệu của mình. Cột và giá trị chèn lấy theo `seedDueInstallment` trong `PremiumCollectionEndToEndIT`.

**`violations` kiểm:**

1. Số kỳ `PAID` bằng `expected`.
2. Mỗi kỳ có đúng một payment `SUCCEEDED`, và `last_payment_id` của kỳ là payment đó.
3. Mỗi tài khoản có đúng một `debit_request` `SUCCEEDED`, một bút toán `D`, số dư `OPENING - PREMIUM`.
4. Outbox của Payment và Policy không còn dòng khác `SENT`.
5. Tổng offset của bốn topic `.DLT` bằng 0.

- [ ] **Bước 1:** test cho phần ghép kết quả thành thông báo, với dữ liệu giả: hai bút toán nợ thì thông báo có mã tài khoản và số bút toán.
- [ ] **Bước 2: chạy thật:** `seed` 20 kỳ khi hệ thống bình thường. Mong đợi: `violations` rỗng.
- [ ] **Bước 3: phá thử:** thêm tay một bút toán nợ thứ hai cho một tài khoản của lần chạy đó. Mong đợi: `violations` nêu đúng tài khoản ở mục 3.
- [ ] **Bước 4: commit** `test(k8s): seed due premiums and check the money invariants`.

### Task 11: cập nhật và bản lỗi

**File:** sửa `infra/k8s/scenarios.py`.

- [ ] **Bước 1: `rolling_update()`.** Trong `Load`: chờ có lệnh trừ tiền đầu tiên, `rollout restart` Payment và Policy, `rollout status`, chờ thêm 5 giây. Điều kiện để kịch bản có nghĩa: tên mọi pod đã đổi, và có bút toán nợ ở cả ba khoảng trước, trong, sau lúc thay pod. Thiếu một khoảng là đỏ. Rồi `wait_settled` và `violations`.
- [ ] **Bước 2: `bad_release()`.** Trong `Load`: đổi `DB_HOST` của Payment sang tên không tồn tại, chờ pod mới khởi động lại ít nhất một lần, `rollout undo`, `rollout status`. Một luồng đọc `readyReplicas` mỗi giây; thấp nhất phải là 2. Phải có bút toán nợ trong lúc bản lỗi còn đó. Rồi `wait_settled` và `violations`.
- [ ] **Bước 3: phá thử:** chạy `bad_release` với `maxUnavailable: 1`. Mong đợi: đỏ vì `readyReplicas` xuống 1.
- [ ] **Bước 4: commit** `test(k8s): prove premiums are collected once across updates and rollbacks`.

### Task 12: pod chết giữa lúc trừ tiền

**File:** sửa `infra/k8s/scenarios.py`.

- [ ] **Bước 1: `crash_mid_debit()`** theo thứ tự:
  1. Lấy PID trên node của container một pod Payment (`crictl ps`, `crictl inspect`).
  2. Tạo 30 tài khoản, mở một phiên `psql` giữ `SELECT ... FOR UPDATE` trên cả 30 (`application_name = 'k8s-lock'`), rồi mới tạo hợp đồng và kỳ phí.
  3. Hỏi mỗi 0,2 giây tới khi có 3 payment `PROCESSING` (mỗi partition một lệnh đang treo), rồi `kill -9` PID đó từ node ngay. Ngân hàng giả bỏ cuộc sau 5 giây chờ khóa, nên phải kịp trong khoảng này.
  4. Đóng phiên giữ khóa bằng `pg_terminate_backend`.
  5. `wait_settled` tối đa 6 phút, rồi `violations`.
- [ ] **Bước 2: điều kiện để kịch bản có nghĩa**, thiếu là đỏ:
  - container của pod bị giết có `restartCount` tăng;
  - có ít nhất một payment đi thẳng `PROCESSING` → `FAILED` với mã `BANK_NOT_RECEIVED`, không qua `UNKNOWN` (payment ở pod còn sống sẽ qua `UNKNOWN`);
  - kỳ của payment đó có payment thứ hai `SUCCEEDED`.
- [ ] **Bước 3: phá thử:** chạy với job đối soát bị tắt. Mong đợi: đỏ vì kỳ phí không bao giờ xong.
- [ ] **Bước 4: commit** `test(k8s): prove a pod killed mid-debit never charges twice`.

### Task 13: CI và số đo

**File:** sửa `.github/workflows/k8s-ci.yml`, thiết kế (thêm mục số đo), `README.md`, `infra/k8s/README.md`.

- [ ] **Bước 1:** thêm bước `make k8s-scenarios` sau `make k8s-check`.
- [ ] **Bước 2:** chạy bộ kịch bản 5 lần liên tiếp trên cùng một cụm. Lần nào đỏ thì tìm nguyên nhân gốc, không tăng thời gian chờ cho qua.
- [ ] **Bước 3:** ghi vào thiết kế: thời gian từng bước, RAM, ổ đĩa, số lệnh trừ tiền diễn ra trong lúc thay pod, thời gian hồi phục sau khi pod chết. README thêm đoạn ngắn về ba kịch bản và kết quả.
- [ ] **Bước 4: commit** `ci: run the money scenarios on k3d` và `docs(k8s): record scenario results`.

## Kết thúc mỗi PR

1. Chạy lại mọi lệnh kiểm của PR đó trên commit cuối, đọc kết quả. PR 1 thêm `make e2e`, vì jar của Payment và Policy có thêm lớp mới.
2. Một reviewer độc lập (model Opus) đọc cả nhánh, nhận mục "Trọng tâm review". Sửa lỗi nghiêm trọng và quan trọng, mỗi lỗi có test đỏ trước.
3. `make k8s-down` để trả lại RAM.
4. Báo Thien, hỏi trước khi push và mở PR. Mô tả PR có ghi chú phỏng vấn.
