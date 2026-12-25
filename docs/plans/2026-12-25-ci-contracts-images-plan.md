# Kế hoạch triển khai: CI kiểm hợp đồng sự kiện hai chiều và chạy thử image

> **Cho agent thực thi:** BẮT BUỘC dùng sub-skill `superpowers:subagent-driven-development` hoặc `superpowers:executing-plans` để làm từng task. Các bước dùng checkbox (`- [ ]`).

**Mục tiêu:** PR làm hỏng hợp đồng sự kiện, hoặc làm image không khởi động được, thì CI đỏ và nói rõ vì sao.

**Kiến trúc:** `contracts/check.py` so từng `.avsc` với bản trên `origin/main`; hook trên máy và CI gọi cùng các hàm đó. Một file Compose chồng lên hạ tầng sẵn có để build và khởi động từng image; một workflow dùng chung được workflow của từng service gọi.

**Công nghệ:** Python 3.12 thư viện chuẩn, GNU Make, GitHub Actions (`workflow_call`), Docker Compose (máy GitHub 5.1.3 trên `ubuntu-26.04`, máy Thien 5.7.1), Spring Boot 3.5, uv. Không thêm thư viện hay action mới.

**Trạng thái:** Thien duyệt kế hoạch này ngày 25/12/2026, làm native.

**Thiết kế (duyệt 25/12/2026):** [2026-12-25-ci-contracts-images-design.md](2026-12-25-ci-contracts-images-design.md).

**Chia PR:** PR 1 = Task 1 đến 4, nhánh `chore/ci-contracts-images`. PR 2 = Task 5 đến 8, nhánh mới `chore/ci-image-smoke` tách từ `main` sau khi PR 1 vào `main`, vì cả hai cùng sửa `Makefile`, `README.md` và `CLAUDE.md`.

## Ràng buộc chung

- Không sửa nội dung `.avsc`, migration, code nghiệp vụ hay API.
- `contracts/check.py` chỉ dùng thư viện chuẩn, chạy được bằng `uv run --no-project` (hook) và `python3` (CI).
- Mật khẩu chỉ lấy từ `.env.example`. Không đọc `.env`.
- Chạy thử image dùng project Compose `insurbank-smoke`. Không đụng project `insurbank`, volume hay container khác. Không `down -v`.
- Docstring, comment, ADR, thông báo lỗi: tiếng Việt. README và commit message: tiếng Anh.
- Máy của Thien thường còn dưới 2 GB RAM trống: chỉ chạy một service một lúc, không chạy song song với Maven.
- Commit theo Conventional Commits, kết thúc bằng dòng `Co-Authored-By` của phiên. Duyệt kế hoạch này là cho phép commit ở máy. **Push và mở PR phải hỏi Thien riêng.**

## Trọng tâm review

1. **Không đọc được `origin/main`:** phải đỏ, không được coi mọi file là mới rồi báo xanh (Task 2).
2. **Nhánh cũ hơn `main`:** `main` vừa thêm một `.avsc` mà nhánh chưa có thì bị báo "xóa hợp đồng". Thông báo phải gợi ý merge `main` (Task 2).
3. **Chỉ đổi `doc` hoặc cách trình bày JSON:** phải qua (Task 1). Bản đầu cho qua cả đổi thứ tự field; review cho thấy producer bản cũ ghi theo vị trí nên giờ bị chặn (ADR-0019).
4. **In tiếng Việt ra console Windows:** Python ở đó dùng `cp1252` và văng `UnicodeEncodeError` (đã thử), che mất thông báo lỗi thật (Task 2).
5. **Chạy thử image trên máy:** không được để lại volume, và thất bại thì còn container để xem log (Task 5).

## Điểm bổ sung so với thiết kế

| Điểm | Lý do |
| --- | --- |
| Thêm `make contracts-test` | Thiết kế đòi chạy lại được cả hai phần trên máy bằng một lệnh |
| Khi thử image thất bại, `make image-smoke` để nguyên container; có thêm `image-smoke-logs` và `image-smoke-down` | Lệnh gộp kiểu `\|\| { ...; }` không chạy khi `make` trên Windows dùng `cmd` |
| ADR-0004 giữ nguyên, chỉ sửa dòng của nó trong bảng ADR | Quy định của repo: ADR đã `Accepted` thì không sửa |

---

# PR 1: hợp đồng sự kiện

### Task 1: luật so hai schema

**File:**
- Tạo: `contracts/check.py`
- Test: `contracts/test_check.py`

**Giao diện tạo ra:**

```python
NAMESPACE = "com.insurbank.events.v1"
def schema_errors(path: str, schema: dict) -> list[str]                    # luật không cần main
def compatibility_errors(path: str, old: dict, new: dict) -> list[str]     # luật 1 đến 5
```

Mỗi lỗi là một dòng bắt đầu bằng `path`, có tên field trong dấu backtick và cách sửa.

- [ ] **Bước 1: viết test.** `unittest`, không đọc file: schema mẫu dựng trong test.

```python
def event(*extra, **over):
    fields = [
        {"name": "eventId", "type": {"type": "string", "logicalType": "uuid"}},
        {"name": "occurredAt", "type": {"type": "long", "logicalType": "timestamp-millis"}},
        {"name": "amount", "type": money(2)},
        {"name": "bankReference", "type": "string"},
        {"name": "note", "type": ["null", "string"], "default": None},
    ]
    return {"type": "record", "name": "E", "namespace": check.NAMESPACE, "fields": fields + list(extra), **over}

def money(scale):
    return {"type": "bytes", "logicalType": "decimal", "precision": 19, "scale": scale}
```

`compatibility_errors("E.avsc", event(), new)`: các ca phải bị chặn, mỗi ca đúng một lỗi và lỗi chứa tên trong cột cuối:

| Test | `new` khác `event()` ở chỗ | Lỗi chứa |
| --- | --- | --- |
| `test_blocks_new_field_without_default` | thêm `{"name": "x", "type": "string"}` | `` `x` `` |
| `test_blocks_removed_required_field` | bỏ `bankReference` | `` `bankReference` `` |
| `test_blocks_money_scale_change` | `amount` là `money(0)` | `` `amount` `` |
| `test_blocks_widened_type` | field `n` từ `int` sang `long` (có ở cả hai bản) | `` `n` `` |
| `test_blocks_dropped_default` | `note` không còn `default` | `` `note` `` |
| `test_blocks_renamed_record` | `name="F"` | `` `F` `` |

`test_rename_reports_both_sides`: đổi tên `bankReference` thành `bankRef` cho đúng hai lỗi, một lỗi cho mỗi tên.

Các ca phải trả `[]`: `test_allows_same_schema`; `test_allows_new_field_with_default` (`"default": None`); `test_allows_removing_optional_field` (bỏ `note`); `test_ignores_doc` (thêm `doc` ở record và ở field).

`schema_errors`: `event()` trả `[]`; `namespace="x"`, `type="enum"`, thiếu `eventId`, và `amount` là `money(0)` mỗi ca đúng một lỗi.

- [ ] **Bước 2: chạy, phải hỏng.** `python -m unittest discover -s contracts` → `ModuleNotFoundError: No module named 'check'`.

- [ ] **Bước 3: viết hai hàm.** Chuyển bốn luật và `MONEY_NAME_RE` từ `check_avro` trong `.claude/hooks/post_edit.py`, giữ nguyên câu báo lỗi. "Đổi kiểu" là so `type` sau khi đọc JSON bằng `!=`. "Không có `default`" là khóa `default` vắng mặt, không phải giá trị `None`.

- [ ] **Bước 4: chạy lại, phải `OK`.**

- [ ] **Bước 5: commit** `feat(contracts): compare event schemas with main in both directions`.

### Task 2: so cả thư mục với `main` và đưa vào CI

**File:**
- Sửa: `contracts/check.py`, `contracts/test_check.py`, `Makefile`, `.github/workflows/contracts-ci.yml`

**Giao diện:** dùng hai hàm của Task 1. Tạo ra:

```python
RETIRED: frozenset[str] = frozenset()      # tên file của topic đã ngừng hẳn, VD "PremiumDue.avsc"
class BaselineError(Exception): ...
def check_repo(root: Path, ref: str = "origin/main") -> list[str]
def main() -> int                          # 0 sạch, 1 có lỗi hợp đồng, 2 không đọc được main
```

- [ ] **Bước 1: viết test** trên repo git tạm (`tempfile`, `git init`, commit một `E.avsc`, `git update-ref refs/remotes/origin/main HEAD`):
  - `test_unchanged_repo_is_clean`: `[]`.
  - `test_reports_breaking_change_in_working_tree`: sửa file nhưng **chưa commit**, có lỗi. Chạy trên máy trước khi commit phải thấy lỗi.
  - `test_new_contract_is_allowed`: thêm `F.avsc` hợp lệ, `[]`.
  - `test_blocks_deleted_contract`: xóa `E.avsc`, một lỗi có `E.avsc` và có chữ `merge main`.
  - `test_allows_retired_contract`: như trên với `RETIRED` chứa `E.avsc`, `[]`.
  - `test_missing_main_is_an_error`: `ref="origin/khong-co"` ném `BaselineError`.
  - `test_main_without_contracts_is_an_error`: `origin/main` không có file `.avsc` nào, ném `BaselineError`.
  - `test_invalid_json_is_reported`: `E.avsc` hỏng cú pháp, một lỗi có tên file, không văng ngoại lệ.
  - `test_prints_vietnamese_on_a_windows_console`: chạy `check.py` bằng `subprocess` với `PYTHONIOENCODING=cp1252` trong repo tạm có lỗi; mã trả về là 1 và `stderr` không có `UnicodeEncodeError`.

- [ ] **Bước 2: chạy, phải hỏng** vì chưa có `check_repo`.

- [ ] **Bước 3: hiện thực.** Danh sách trên `main` lấy bằng `git ls-tree -r --name-only <ref> contracts/events`, nội dung bằng `git show <ref>:<path>`, đọc UTF-8. Mã lỗi khác 0 của git thành `BaselineError`. `main()` lấy gốc repo từ thư mục hiện tại, đặt `errors="backslashreplace"` và mã hóa UTF-8 cho `stdout`, in từng lỗi một dòng; sạch thì in số hợp đồng đã so.

- [ ] **Bước 4: chạy lại, phải `OK`,** rồi `python contracts/check.py` trong repo này → mã 0, "4 hợp đồng".

- [ ] **Bước 5: thêm vào `Makefile`** và `.PHONY`:

```make
contracts-test: ## So hợp đồng sự kiện với origin/main (không cần Docker)
	$(PYTHON) -m unittest discover -s contracts
	$(PYTHON) contracts/check.py
```

- [ ] **Bước 6: sửa `contracts-ci.yml`:** thay dòng ghi chú "Tuần 11" bằng hai bước, đặt trước bước lint OpenAPI:

```yaml
      # checkout chỉ tải commit của PR: phải tải thêm main để có bản mà so
      - name: Fetch main
        run: git fetch --no-tags --depth=1 origin +refs/heads/main:refs/remotes/origin/main
      - name: Compare event contracts with main
        run: make contracts-test PYTHON=python3
```

- [ ] **Bước 7: phá thử.** Tạm đổi `scale` của `PaymentSucceeded.amount` thành 0, chạy `make contracts-test`: mã khác 0, nêu `` `amount` ``. Trả file về, `git status` sạch.

- [ ] **Bước 8: commit** `ci(contracts): fail when an event contract breaks against main`.

### Task 3: hook dùng chung bộ luật

**File:** sửa `.claude/hooks/post_edit.py`, `.claude/README.md`.

**Giao diện:** dùng `schema_errors`, `compatibility_errors`. `check_avro(rel, text)` giữ nguyên chữ ký.

- [ ] **Bước 1: thấy lỗ hổng trước.** Làm trong một bản `git clone` ở thư mục tạm, vì hook ghi vào `.claude/state` và hook Stop đọc file đó. Bỏ field `bankReference` khỏi `PaymentSucceeded.avsc` của bản tạm, rồi gọi hook như Claude Code gọi, với `CLAUDE_PROJECT_DIR` trỏ vào bản tạm:

```bash
echo '{"tool_name":"Edit","tool_input":{"file_path":"contracts/events/PaymentSucceeded.avsc"}}' | uv run --no-project -q .claude/hooks/post_edit.py; echo "ma $?"
```

Mong đợi hiện tại: `ma 0` (hook cũ không thấy).

- [ ] **Bước 2: sửa hook.** Thêm `PROJECT_DIR / "contracts"` vào `sys.path` rồi import từ `check`. `check_avro` còn ba việc: đọc JSON, gọi `schema_errors`, và gọi `compatibility_errors` khi `file_on_main` có bản cũ. Xóa `AVRO_NAMESPACE`, `MONEY_NAME_RE` và `_is_money_decimal` khỏi hook.

- [ ] **Bước 3: chạy lại lệnh ở bước 1:** `ma 2`, nêu `` `bankReference` ``. Trả file về, chạy lại: `ma 0`. Chạy hook mới từ repo, `CLAUDE_PROJECT_DIR` vẫn trỏ vào bản tạm đã chép `contracts/check.py`. Xóa bản tạm.

- [ ] **Bước 4:** `.claude/README.md` đổi "BACKWARD compatibility" thành "two-way compatibility", chạy `make contracts-test`, commit `chore(claude): share the event contract rules between the hook and CI`.

### Task 4: Registry mức FULL, ADR-0019, tài liệu

**File:**
- Tạo: `docs/adr/0019-two-way-event-compatibility.md`
- Sửa: `infra/docker/docker-compose.yml:122`, `tests/e2e/.../E2eEnvironment.java:102`, `docs/adr/README.md`, `docs/architecture.md:174`, `contracts/README.md`, `README.md`, `CLAUDE.md`

- [ ] **Bước 1:** đổi `backward` thành `full` ở Compose và `E2eEnvironment`, comment trỏ ADR-0019.

- [ ] **Bước 2: kiểm với Registry thật.** Bật riêng Kafka và Schema Registry bằng project `insurbank-smoke-registry`, thêm một file Compose tạm ngoài repo để bỏ `ports` và thay volume bằng `tmpfs`. Gọi API từ trong container. `GET /config` phải trả `FULL`. Đăng ký `PaymentSucceeded`, rồi hỏi `/compatibility` cho ba bản: thêm field có `default` → `true`; xóa `bankReference` → `false`; `scale` 0 → `true`. Ca cuối là bằng chứng cần `check.py`. Dọn container.

- [ ] **Bước 3: đối chiếu với Avro Java 1.12.0:** chạy mọi ca của Task 1 qua `SchemaCompatibility` theo hai chiều. Không được có ca nào Java chặn mà `check.py` cho qua. Ghi bảng kết quả vào mô tả PR.

- [ ] **Bước 4: ADR-0019**, trạng thái `Supersedes ADR-0004 (chỉ mức tương thích)`. Nội dung: hai service vừa gửi vừa nhận nên không có thứ tự nâng cấp nào an toàn với BACKWARD; quyết định là FULL ở Registry và `check.py` chặt hơn FULL; bảng phương án lấy từ mục 4.2 của thiết kế; giới hạn chỉ so với bản mới nhất trên `main`; câu trả lời phỏng vấn. Trong `docs/adr/README.md`: thêm dòng 0019, dòng 0004 thành `Accepted; compatibility level superseded by ADR-0019`.

- [ ] **Bước 5: tài liệu.** `contracts/README.md`: luật 1 thành hai chiều, thêm bảng thay đổi được và không được, cách ngừng một topic (`RETIRED`), lệnh `make contracts-test`. `README.md`: dòng Schema Registry, danh sách lệnh, bảng quyết định thêm 0019. `CLAUDE.md`: mục "Quy ước Avro", mục Lệnh, dòng `post_edit.py`. `architecture.md`: compatibility `FULL`.

- [ ] **Bước 6: kiểm.** `grep -rn BACKWARD` trong `README.md`, `CLAUDE.md`, `contracts`, `infra`, `tests`, `.claude`, `docs/architecture.md` chỉ còn chỗ giải thích vì sao không dùng. `docker compose ... config -q` sạch. `make e2e` ở máy nếu còn từ 3 GB RAM trống; không thì ghi rõ là chờ CI của PR, vì `e2e.yml` chạy khi `tests/e2e` đổi.

- [ ] **Bước 7: commit** `feat(contracts): require full compatibility for event schemas`.

---

# PR 2: chạy thử image

### Task 5: khung chạy thử và AI Service

**File:**
- Tạo: `infra/docker/docker-compose.smoke.yml`
- Sửa: `services/ai-intelligent-service/Dockerfile`, `Makefile`

**Giao diện tạo ra:** `make image-smoke SERVICE=<ten>`, `make image-smoke-logs`, `make image-smoke-down`. Tên service trong Compose: `payment-service`, `policy-service`, `api-gateway`, `ai-intelligent-service`.

- [ ] **Bước 1: `Makefile`:**

```make
SMOKE = docker compose -p insurbank-smoke -f infra/docker/docker-compose.yml \
        -f infra/docker/docker-compose.smoke.yml --env-file .env.example

image-smoke: ## Build image của một service và khởi động với hạ tầng thật, VD: make image-smoke SERVICE=payment-service
	$(if $(SERVICE),,$(error Thiếu SERVICE, VD: make image-smoke SERVICE=payment-service))
	$(SMOKE) up --build --wait $(SERVICE)
	$(SMOKE) down

image-smoke-logs: ## Trạng thái và log của lần chạy thử vừa thất bại
	$(SMOKE) ps -a
	$(SMOKE) logs --tail=200

image-smoke-down: ## Dọn lần chạy thử vừa thất bại
	$(SMOKE) down
```

- [ ] **Bước 2: `docker-compose.smoke.yml`, phần hạ tầng và AI:**
  - `payment-db`, `policy-db`, `redis`: `ports: !reset []`, `volumes: !reset []`, thư mục dữ liệu là `tmpfs`.
  - `ai-db`: như trên, nhưng `volumes: !override` giữ lại `./initdb/ai-db` (tạo extension `vector`).
  - `ai-migrate`: build từ Dockerfile của AI, chạy `alembic upgrade head`, chờ `ai-db` khỏe.
  - `ai-intelligent-service`: cùng image, chờ `ai-migrate` với `service_completed_successfully`; healthcheck gọi `/health` bằng `python -c` vì image không có `curl`.
  - Biến của cả hai: `DATABASE_URL` (`postgresql+asyncpg://...@ai-db:5432/ai_db`), `PRICE_REFERENCE_PATH=/config/price_reference.csv` (mount chỉ đọc từ `mock-data/`), `GEMINI_API_KEY` rỗng.
  - Healthcheck chung: `interval: 3s`, `timeout: 4s`, `retries: 60`.

- [ ] **Bước 3: chạy, phải hỏng.** `make image-smoke SERVICE=ai-intelligent-service` → mã khác 0, `ai-migrate` báo `No 'script_location' key found in configuration`. `make image-smoke-logs` phải in được dòng đó. Rồi `make image-smoke-down`.

- [ ] **Bước 4: sửa Dockerfile của AI:** thêm `COPY alembic.ini ./` và `COPY alembic ./alembic` cạnh `prompts`; hai lệnh `uv sync` thêm `--locked`; `uv.lock*` thành `uv.lock`. Thêm chú thích: bảng giá không nằm trong image, phải mount và đặt `PRICE_REFERENCE_PATH`.

- [ ] **Bước 5: chạy lại, phải mã 0.** So `docker volume ls -q` trước và sau: không thêm volume nào. `docker ps -a` không còn container `insurbank-smoke-*`.

- [ ] **Bước 6: commit** `fix(ai): ship migrations in the image and smoke-test it`.

### Task 6: ba service Java

**File:** sửa `services/{payment-service,policy-service,api-gateway}/Dockerfile`, `infra/docker/docker-compose.smoke.yml`.

- [ ] **Bước 1: Dockerfile:** bỏ dòng `dependency:go-offline` ở cả ba. Chú thích ngắn: thư viện đã nằm trong cache mount, còn `go-offline` tải thêm nhiều thứ build không cần.

- [ ] **Bước 2: thêm ba service vào Compose chạy thử,** `context` là gốc repo:

| Service | Chờ khỏe | Biến | Healthcheck (`wget -qO-`) | `mem_limit` |
| --- | --- | --- | --- | --- |
| `payment-service` | `payment-db`, `redis` | `SPRING_PROFILES_ACTIVE=local`, `DB_HOST=payment-db`, `DB_PORT=5432`, `PAYMENT_DB_PASSWORD`, `REDIS_HOST=redis`, `REDIS_PASSWORD` | `:8082/actuator/health` | 768m |
| `policy-service` | `policy-db` | `DB_HOST=policy-db`, `DB_PORT=5432`, `DB_PASSWORD=${POLICY_DB_PASSWORD}` | `:8081/actuator/health` | 768m |
| `api-gateway` | `redis`, `keycloak` | `REDIS_HOST=redis`, `REDIS_PASSWORD`, `GATEWAY_CLIENT_SECRET`, `JWT_ISSUER_URI=http://keycloak:8080/realms/insurbank` | `:8084/actuator/health` | 512m |

`keycloak` thêm `ports: !reset []` và `KC_HOSTNAME=http://keycloak:8080`, vì issuer phải là địa chỉ mà container Gateway gọi được. Comment ở `payment-service`: profile mặc định cố ý không có ngân hàng giả.

- [ ] **Bước 3: chạy từng service một,** chạy nền vì lần đầu tải thư viện lâu: `make image-smoke SERVICE=policy-service`, rồi `payment-service`, rồi `api-gateway`. Mỗi lần mã 0. Ghi lại thời gian.

- [ ] **Bước 4: phá thử Gateway:** tạm đặt `JWT_ISSUER_URI` sang realm không có, chạy lại phải đỏ. Trả về như cũ, `make image-smoke-down`.

- [ ] **Bước 5: commit** `build(java): drop go-offline and smoke-test the service images`.

### Task 7: đưa vào CI

**File:** tạo `.github/workflows/image-smoke.yml`; sửa `payment-ci.yml`, `policy-ci.yml`, `gateway-ci.yml`, `ai-ci.yml`.

- [ ] **Bước 1: workflow dùng chung:**

```yaml
name: Image smoke test

# Workflow của từng service gọi (ADR-0001: mỗi service một pipeline)
on:
  workflow_call:
    inputs:
      service:
        required: true
        type: string

permissions:
  contents: read

jobs:
  smoke:
    runs-on: ubuntu-latest
    timeout-minutes: 20
    env:
      SERVICE: ${{ inputs.service }}
    steps:
      - uses: actions/checkout@v4
      # Không dùng cache GitHub Actions: cache mount (/root/.m2) không được lưu vào đó
      - name: Build the image and start it with real infrastructure
        run: make image-smoke
      - name: Container logs
        if: failure()
        run: make image-smoke-logs
```

- [ ] **Bước 2: bốn workflow service** thêm job sau, và thêm `infra/docker/docker-compose.smoke.yml` cùng `.github/workflows/image-smoke.yml` vào cả hai danh sách `paths`:

```yaml
  image:
    uses: ./.github/workflows/image-smoke.yml
    with:
      service: payment-service        # tên service tương ứng ở từng workflow
```

- [ ] **Bước 3: kiểm cú pháp** bằng cách đọc cả năm file YAML bằng Python, đối chiếu bốn tên `service` với tên trong Compose. Commit `ci: build and start every service image`.

Chỉ PR thật mới chứng minh được bước này. Sau khi Thien cho phép push, đọc kết quả và thời gian của bốn job `image` rồi ghi vào mô tả PR.

### Task 8: tài liệu

**File:** sửa `README.md`, `CLAUDE.md`, `services/ai-intelligent-service/README.md`, `docs/plans/2026-12-25-ci-contracts-images-design.md`.

- [ ] **Bước 1:** `README.md`: thêm `make image-smoke` vào danh sách lệnh, một đoạn ngắn về CI chạy thử image và bằng chứng (image AI từng build xanh mà không khởi động được). `CLAUDE.md`: mục Lệnh, và dòng "thêm biến bắt buộc cho một service thì thêm vào `docker-compose.smoke.yml` cùng PR". README của AI: image cần mount bảng giá, chạy migration bằng `alembic upgrade head` từ image.
- [ ] **Bước 2:** mục 6 của thiết kế: thêm số đo của lần chạy cuối.
- [ ] **Bước 3: commit** `docs(ci): document image smoke tests`.

## Kết thúc mỗi PR

1. Chạy lại mọi lệnh kiểm của PR đó trên commit cuối, đọc kết quả.
2. Một reviewer độc lập (model Opus) đọc cả nhánh, nhận mục "Trọng tâm review". Sửa lỗi nghiêm trọng và quan trọng, mỗi lỗi có test đỏ trước.
3. Báo Thien, hỏi trước khi push và mở PR. Mô tả PR có ghi chú phỏng vấn.
