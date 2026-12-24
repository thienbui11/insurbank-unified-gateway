# Kế hoạch triển khai PR 1: hạ tầng giám sát và cảnh báo trên số liệu đã có

> **Cho agent thực thi:** BẮT BUỘC dùng sub-skill `superpowers:subagent-driven-development` hoặc `superpowers:executing-plans` để làm từng task. Các bước dùng checkbox (`- [ ]`).

**Mục tiêu:** outbox kẹt, đối soát trễ, partition đứng, message vào DLT hay service chết đều bật cảnh báo, và mỗi cảnh báo có test chứng minh nó bật, tắt đúng lúc.

**Kiến trúc:** Prometheus, kafka-exporter và Grafana chạy trong profile Compose `observability`. Cảnh báo là file rule trong repo, kiểm bằng `promtool`. Java chỉ đổi một chỗ: consumer commit offset đầu tiên ngay khi được giao partition, để exporter thấy được lag.

**Công nghệ:** Prometheus 3.13 (LTS), Grafana 13.4, kafka_exporter 1.12, Docker Compose; Java 21, Spring Boot 3.5, Spring Kafka 3.3, JUnit 5 + AssertJ, Testcontainers; GitHub Actions.

**Thiết kế (duyệt 24/12/2026):** [2026-12-24-observability-week11-design.md](2026-12-24-observability-week11-design.md). "Mục X" là mục trong bản thiết kế. PR 2 và PR 3 có kế hoạch riêng, viết sau khi PR 1 vào `main`.

**Viết tắt:** `O` = `infra/observability`, `C` = `infra/docker/docker-compose.yml`, `PAY` / `POL` = `services/{payment,policy}-service`, `PT` = `PAY/src/test/java/com/insurbank/payment`, `QT` = `POL/src/test/java/com/insurbank/policy`.

## Ràng buộc chung

- Image ghim số bản: `prom/prometheus:v3.13.7`, `grafana/grafana:13.4.1`, `danielqsj/kafka-exporter:v1.12.0`. Số bản chỉ nằm ở `C`; `promtool` chạy bằng image của service `prometheus`, không ghi số bản lần thứ hai.
- `make infra-up` không được chạy thêm container nào so với hiện tại.
- Nhãn chỉ nhận giá trị từ tập đóng. Không có số hợp đồng, CIF, token tài khoản, `claimId`, mã số thuế, số hóa đơn trong nhãn, rule hay annotation.
- Không có mật khẩu thật trong repo; `.env.example` chỉ có `change-me-...`. Không đọc hay sửa `.env` của Thien.
- Không thêm bean `ContainerCustomizer` thứ hai: Spring Boot 3.5.7 lấy bean này bằng `getIfUnique()`, có hai bean thì **bỏ qua cả hai**, và listener quay lại chạy trên luồng ảo (lỗi đứng pod đã sửa).
- Tên cảnh báo, `summary` và tiêu đề dashboard: tiếng Anh. Runbook, ADR, comment: tiếng Việt. README: tiếng Anh.
- Commit theo Conventional Commits, kết thúc bằng dòng `Co-Authored-By` của phiên.
- Chạy một phần IT:

  ```bash
  mvn -B -f services/payment-service/pom.xml verify -Dtest=NoUnitTest -Dsurefire.failIfNoSpecifiedTests=false -Dit.test='PremiumDueConsumerIT'
  ```

- Khi chạy Compose để thử, dùng `-p insurbank-demo-obs` và file env sinh riêng trong scratchpad, không đụng project `insurbank` hay volume của Thien. Không chạy `down -v`.
- Duyệt kế hoạch này là cho phép commit cục bộ và tải ba image trên từ Docker Hub (khoảng 120, 400 và 16 MB). **Push và mở PR phải hỏi Thien riêng.**

## Trọng tâm review

Năm tình huống thiết kế ngụ ý nhưng bảng test ở mục 5 chưa nêu. Test nằm ở task sở hữu:

1. **Message đầu tiên của một topic bị kẹt:** kafka-exporter bỏ qua topic mà group chưa commit lần nào, nên không có lag để cảnh báo (Task 3).
2. **Cả hai loại tiền cùng trễ đối soát:** phải thấy hai cảnh báo tách biệt, payment và lệnh chi không che nhau (Task 2).
3. **Group đang rảnh vừa nhận message mới:** offset đứng yên 5 phút trước đó là bình thường, không được báo nhầm (Task 2).
4. **Đổi tên số liệu trong Java mà quên sửa rule:** rule im lặng vĩnh viễn. CI của service phải đỏ (Task 4).
5. **DB treo làm lần scrape kéo dài:** Payment có ba gauge, mỗi gauge chờ kết nối tối đa 3 giây; scrape phải đủ lâu để trả được `NaN` thay vì hết hạn (Task 1, 7).

## Khác thiết kế ở ba điểm (đã ghi vào bản thiết kế)

| Điểm | Lý do |
| --- | --- |
| Consumer commit offset đầu tiên khi được giao partition | Đã đọc mã kafka_exporter v1.12.0: topic chưa có offset commit nào thì bị bỏ qua |
| `OutboxEventFailed` xét 1 giờ thay vì 10 phút | Chưa có Alertmanager nên không ai được báo; cảnh báo tắt sau 10 phút thì người mở dashboard muộn không thấy |
| Bỏ job scrape AI Service tới PR 3 | `prometheus.yml` đang gọi `/metrics` chưa tồn tại, `ServiceDown` sẽ bật mãi |

---

Nhánh `feat/infra-observability` đã tạo từ `origin/main`. Commit đầu tiên là thiết kế và kế hoạch: `docs(plans): add week 11 observability design and plan`.

### Task 1: Prometheus và kafka-exporter trong Compose

**Files:**

- Modify: `C`, `Makefile`, `O/prometheus/prometheus.yml`

**Interfaces, Produces:**

- Service Compose `prometheus` (`127.0.0.1:9090`), `kafka-exporter` (không mở cổng ra host, nghe `:9308`), profile `observability`.
- Job Prometheus: `api-gateway`, `policy-service`, `payment-service`, `kafka`. Rule và dashboard lọc theo đúng các tên này.
- Target Make: `infra-up-obs`, `observability-test`; biến `ENV_FILE ?= .env`.

- [ ] **Bước 1: thêm hai service vào `C`**

  - `prometheus`: mount `../observability/prometheus:/etc/prometheus:ro` và volume `prometheus-data:/prometheus`; `extra_hosts: ["host.docker.internal:host-gateway"]`; `mem_limit: 256m`; command gồm `--config.file=/etc/prometheus/prometheus.yml`, `--storage.tsdb.path=/prometheus`, `--storage.tsdb.retention.time=7d`, `--storage.tsdb.retention.size=512MB`.
  - `kafka-exporter`: command `--kafka.server=kafka:29092`; `depends_on` Kafka `service_healthy`; `restart: on-failure`; `mem_limit: 64m`.

- [ ] **Bước 2: sửa `prometheus.yml`**

  - `scrape_interval` và `evaluation_interval` 15s, `scrape_timeout` 14s (comment lý do: ba gauge × 3 giây chờ kết nối DB, xem Trọng tâm review 5).
  - `rule_files: ["rules/*.yml"]`; thêm job `kafka` tới `kafka-exporter:9308`; bỏ job `ai-intelligent-service`, comment "thêm lại ở PR 3 cùng `/metrics`".

- [ ] **Bước 3: sửa `Makefile`**

  - `COMPOSE` dùng `--env-file $(ENV_FILE)`. `infra-down` và `infra-reset` thêm `--profile observability`. `infra-up-obs`: `$(COMPOSE) --profile observability up -d`.
  - `observability-test` chạy `promtool` ba lần (`check config /etc/prometheus/prometheus.yml`, `check rules /etc/prometheus/rules/insurbank.yml`, `test rules /etc/prometheus/tests/insurbank_test.yml`) bằng:

    ```bash
    $(COMPOSE) run --rm --no-deps -T --entrypoint promtool prometheus <lệnh con>
    ```

- [ ] **Bước 4: kiểm profile**

  Run: `docker compose -f infra/docker/docker-compose.yml --env-file .env.example config --services`
  Expected: đúng 9 service hiện có (không có `ollama`, `prometheus`, `kafka-exporter`).
  Run: thêm `--profile observability`. Expected: thêm đúng hai service mới.

- [ ] **Bước 5: chạy thử**

  Run: `up -d prometheus kafka-exporter kafka` với `-p insurbank-demo-obs`, rồi `curl -s 'http://127.0.0.1:9090/api/v1/targets?state=active'`.
  Expected: bốn job; `kafka` là `up`; ba job Java `down` vì chưa chạy service; không có job AI.

- [ ] **Bước 6: commit** `feat(infra): run Prometheus and kafka-exporter in an observability profile`

### Task 2: bảy cảnh báo (tám rule) có test

**Files:**

- Create: `O/prometheus/tests/insurbank_test.yml`, `O/prometheus/rules/insurbank.yml`

**Interfaces:**

- Consumes: tên job ở Task 1; `make observability-test`.
- Produces: file rule, group `insurbank`. Mọi rule có nhãn `severity`, annotation `summary` và `runbook: docs/runbook-alerts.md#<tên cảnh báo viết thường>`.

| Cảnh báo | `expr` | `for` | `severity` | `summary` |
| --- | --- | --- | --- | --- |
| `ServiceDown` | `up == 0` | 1m | critical | `{{ $labels.job }} cannot be scraped` |
| `OutboxStuck` | `max by (job) (outbox_oldest_new_age_seconds) > 60` | 1m | critical | `Oldest unsent event in {{ $labels.job }} has waited {{ $value \| humanizeDuration }}` |
| `OutboxEventFailed` | `sum by (job) (increase(outbox_relay_events_total{result="failed"}[1h])) > 0` | – | critical | `{{ $labels.job }} has an event that will never be sent without a fix` |
| `PaymentReconciliationLate`, nhãn `kind: payment` | `max by (job) (payment_awaiting_reconciliation_oldest_age_seconds) > 1800` | 1m | critical | `A payment has waited {{ $value \| humanizeDuration }} for reconciliation` |
| `PaymentReconciliationLate`, nhãn `kind: disbursement` | `max by (job) (payment_disbursement_awaiting_reconciliation_oldest_age_seconds) > 1800` | 1m | critical | `A claim payout has waited {{ $value \| humanizeDuration }} for reconciliation` |
| `KafkaPartitionStalled` | `kafka_consumergroup_lag > 0 and changes(kafka_consumergroup_current_offset[5m]) == 0` | 5m | critical | `{{ $labels.consumergroup }} makes no progress on {{ $labels.topic }}-{{ $labels.partition }}` |
| `DeadLetterReceived` | `sum by (topic) (delta(kafka_topic_partition_current_offset{topic=~".+[.]DLT"}[1h])) > 0` | – | critical | `{{ $labels.topic }} received a message` |
| `BusinessMetricUnreadable` | `count by (job) (a != a or b != b or c != c)` với `a`, `b`, `c` là ba gauge tuổi ở trên | 2m | warning | `{{ $labels.job }} cannot read its business metrics (database unavailable?)` |

`x != x` chỉ đúng khi `x` là `NaN`. `$value` không xuất hiện ở rule dùng `increase`/`delta`, vì Prometheus ngoại suy ra số lẻ.

- [ ] **Bước 1: viết test trước.** `interval` và `evaluation_interval` đều 15s. Mỗi dòng "bật" là một `alert_rule_test` có đủ `exp_labels` và `exp_annotations`; mỗi dòng "không bật" có `exp_alerts: []`.

| Nhóm test | Chuỗi đầu vào | Mong đợi |
| --- | --- | --- |
| Service chết | `up{job="payment-service"}`: `1x8 0x12` | 3m: không; 3m30s: bật |
| Sự cố tuần 10 | `outbox_oldest_new_age_seconds{job="policy-service"}`: `0+15x11 177.6 0x20` | 2m: không; 2m30s: bật, "2m 30s"; 3m30s: không |
| Sau khi sửa tuần 10 | cùng số liệu: `0 3.8 0 0 3.8 0x20` | 2m30s: không |
| Hai pod một DB | hai `instance`, cùng `0+15x20` | 2m30s: **một** cảnh báo |
| Sự kiện hỏng | `outbox_relay_events_total{result="failed"}`: `0x4 1x20`; `{result="retry"}`: `0+1x24` | 2m: bật một; 30s: không |
| Đối soát, chỉ lệnh chi trễ | payment `0x30`, disbursement `1700+15x30` | 2m: không; 3m: bật, chỉ `kind="disbursement"` |
| Đối soát, cả hai trễ | cả hai `1900x20` | 2m: hai cảnh báo |
| Partition đứng | lag `0x3 1x40`, offset `7x43` | 5m: không; 6m30s: bật |
| Rảnh rồi nhận message | lag `0x30 1 0x12`, offset `5x30 5 6x12` | 7m45s (đúng lúc lag = 1): không; 10m: không |
| Bận nhưng khỏe | lag `3x43`, offset `0+2x43` | 9m: không |
| DLT | `...claim.approved.v1.DLT`: `0x4 1x20`; `...claim.approved.v1`: `0+1x24` | 2m: bật, chỉ topic `.DLT` |
| DB lỗi | `outbox_oldest_new_age_seconds{job="payment-service"}`: 16 lần `NaN` | 2m30s: `BusinessMetricUnreadable` bật, `OutboxStuck` không |

- [ ] **Bước 2:** tạo file rule rỗng (`groups: []`), chạy `make observability-test`. Expected: `check config` đạt, `test rules` FAILED ở mọi dòng "bật".
- [ ] **Bước 3:** viết tám rule theo bảng. Chạy lại. Expected: `SUCCESS`.
- [ ] **Bước 4: thử phá.** Đổi tạm `> 60` thành `> 600`: ca "Sự cố tuần 10" phải đỏ. Đổi tạm `for: 5m` của `KafkaPartitionStalled` thành `0s`: ca "Rảnh rồi nhận message" phải đỏ. Hoàn nguyên.
- [ ] **Bước 5: commit** `feat(infra): add tested alert rules for outbox, reconciliation and Kafka`

### Task 3: consumer commit offset đầu tiên

**Files:**

- Modify: `KafkaConsumerConfig.java` của Payment và Policy (`infrastructure/messaging`)
- Test: `PT/support/AbstractKafkaIT.java`, `PT/adapter/in/messaging/PremiumDueConsumerIT.java`, `QT/support/AbstractKafkaIT.java`, `QT/adapter/in/messaging/PolicyKafkaIT.java`

**Interfaces, Produces:**

- Bean hiện có `listenersOnPlatformThreads` đổi tên thành `listenerContainerCustomizer`, cùng kiểu, làm thêm một việc: `setAssignmentCommitOption(AssignmentCommitOption.ALWAYS)`.
- `AbstractKafkaIT`: `protected Map<TopicPartition, Long> committedOffsets()` (bỏ partition chưa commit) và `protected static List<TopicPartition> partitions(String topic)`.

Vì sao an toàn: Spring Kafka chỉ commit cho partition **chưa có** offset (`collectAndCommitIfNecessary`), tại vị trí hiện tại. `auto-offset-reset` là `earliest` nên vị trí đó là đầu partition, không bỏ sót message nào. Mặc định (`LATEST_ONLY_NO_TX`) không commit gì khi reset là `earliest`.

- [ ] **Bước 1: test offset đầu** ở cả hai service (Payment: `PREMIUM_DUE`, `CLAIM_APPROVED`; Policy: `PAYMENT_SUCCEEDED`, `PAYMENT_FAILED`)

  ```java
  @Test
  @DisplayName("Được giao partition là commit offset đầu ngay: chưa commit thì kafka-exporter không báo lag (ADR-0018)")
  void shouldCommitInitialOffsetOnEveryAssignedPartition() {
      await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(committedOffsets().keySet())
              .containsAll(partitions(PREMIUM_DUE)).containsAll(partitions(CLAIM_APPROVED)));
  }
  ```

- [ ] **Bước 2:** chạy riêng từng test (`-Dit.test='PremiumDueConsumerIT#shouldCommitInitialOffsetOnEveryAssignedPartition'`, tương tự `PolicyKafkaIT`), vì container Kafka mới thì chưa test nào commit. Expected: FAIL sau 30 giây, tập offset rỗng.
- [ ] **Bước 3:** sửa hai `KafkaConsumerConfig`, Javadoc nêu lý do và cảnh báo "chỉ được có một bean loại này". Chạy lại. Expected: PASS, và `shouldRunKafkaListenersOnPlatformThreads` vẫn PASS.
- [ ] **Bước 4: test ghim lý do chọn exporter** (chỉ Payment, `PremiumDueConsumerIT`): `shouldKeepCommittedOffsetBehindWhileMessageIsBeingRetried`

  Giữ khóa `lock:policy:{policyId}` bằng `DistributedLockPort.callWithLock` ở một luồng khác, gửi một `PremiumDue` của hợp đồng đó, chờ listener nhận rồi khẳng định:
  - offset đã commit của partition đó nhỏ hơn cuối partition đúng 1, và vẫn vậy sau 5 giây;
  - `records-lag` của đúng partition đó, lấy từ `listeners.getListenerContainer("premium-due-consumer").metrics()`, bằng 0. Không dùng `records-lag-max` vì nó nhớ giá trị lớn nhất của các test trước (comment: "dòng này đỏ sau khi nâng kafka-clients thì xem lại ADR-0018");
  - nhả khóa → `awaitConsumerCaughtUp(PREMIUM_DUE)` và tài khoản bị trừ đúng một lần.

- [ ] **Bước 5:** chạy test trên. Expected: PASS ngay (đây là test mô tả hành vi có sẵn). Kiểm test có tác dụng: bỏ tạm việc giữ khóa thì khẳng định đầu tiên phải đỏ.
- [ ] **Bước 6:** `mvn -B verify` cả hai service. Expected: xanh.
- [ ] **Bước 7: commit** `fix(messaging): commit initial consumer offsets so lag is always visible`

### Task 4: hợp đồng tên số liệu giữa Java và rule

**Files:**

- Create: `PT/infrastructure/observability/MonitoringContractIT.java`, `QT/infrastructure/observability/MonitoringContractIT.java`, `PT/support/MonitoringFiles.java`, `QT/support/MonitoringFiles.java`
- Modify: `.github/workflows/payment-ci.yml`, `.github/workflows/policy-ci.yml` (thêm `infra/observability/**` vào `paths`, cả `push` và `pull_request`)

**Interfaces, Produces:**

```java
/** Tên số liệu mà rule và dashboard dùng, đọc từ ../../infra/observability. Hai service không chia sẻ code nên mỗi bên một bản. */
public final class MonitoringFiles {
    // Lấy từ mọi `expr` của rules/*.yml (SnakeYAML) và dashboards/*.json (Jackson). Chưa có dashboard thì chỉ đọc rule.
    public static SortedSet<String> metricNames(String... prefixes);
}
```

- [ ] **Bước 1: viết IT**

  ```java
  @AutoConfigureObservability(tracing = false)                       // @SpringBootTest mặc định không tạo PrometheusMeterRegistry
  @TestPropertySource(properties = "insurbank.outbox.relay.enabled=true")   // gauge outbox nằm trong OutboxRelay; lịch chạy ở profile test là 1 giờ
  class MonitoringContractIT extends AbstractPaymentIT {
      @Test void shouldExposeEveryMetricUsedByAlertsAndDashboards()
  }
  ```

  Payment lấy tiền tố `payment_`, `outbox_`; Policy lấy `policy_`, `outbox_`. Khẳng định tập tên không rỗng, và mỗi tên có ít nhất một dòng trong `PrometheusMeterRegistry.scrape()` bắt đầu bằng tên đó rồi tới `{` hoặc dấu cách. Payment khẳng định thêm: tập tên chứa cả hai gauge đối soát.

- [ ] **Bước 2:** chạy. Expected: PASS.
- [ ] **Bước 3: thử phá.** Đổi tạm tên gauge `outbox.oldest.new.age` trong `OutboxRelay` của Payment. Expected: FAIL, thông báo nêu `outbox_oldest_new_age_seconds`. Hoàn nguyên.
- [ ] **Bước 4: commit** `test(observability): fail the build when an alert uses a metric that no longer exists`

### Task 5: topic DLT thiếu, tái hiện rồi sửa

**Files:**

- Modify: `C` (lệnh của `kafka-init`)

**Interfaces, Consumes:** jar Payment có Task 3; Prometheus và rule ở Task 1, 2.

- [ ] **Bước 1: tái hiện với `kafka-init` cũ.** Trong project `insurbank-demo-obs`: bật Postgres, Redis, Kafka, Schema Registry, Prometheus, kafka-exporter; đóng gói và chạy Payment (`local`). Gửi một message không phải Avro:

  ```bash
  echo 'not-avro' | docker exec -i insurbank-demo-obs-kafka-1 kafka-console-producer --bootstrap-server kafka:29092 --topic insurbank.claim.approved.v1
  ```

  Expected: log Payment báo không ghi được DLT; offset đã commit đứng yên; `KafkaPartitionStalled` bật sau 5 đến 7 phút. Ghi lại thời gian, và giá trị `kafka_consumer_fetch_manager_records_lag` của Kafka client cùng lúc đó.
  Nếu message **không** làm đứng partition: dừng, sửa lại nhận định trong thiết kế mục 4.1, rồi mới làm tiếp.

- [ ] **Bước 2: sửa `kafka-init`:** danh sách chỉ còn bốn topic gốc; vòng lặp tạo `$t` và `$t.DLT` cho **mọi** topic, để không thể quên lần nữa.
- [ ] **Bước 3:** chạy lại `kafka-init`. Expected: 8 topic; message chuyển sang `insurbank.claim.approved.v1.DLT`; `KafkaPartitionStalled` tắt; `DeadLetterReceived` bật; không có lệnh chi nào trong `payment.disbursement`.
- [ ] **Bước 4: commit** `fix(infra): create a dead-letter topic for every event topic`

### Task 6: Grafana và dashboard Money flow

**Files:**

- Create: `O/grafana/provisioning/datasources/prometheus.yml`, `O/grafana/provisioning/dashboards/insurbank.yml`, `O/grafana/dashboards/money-flow.json`
- Modify: `C`, `.env.example`, `O/grafana/dashboards/README.md`

**Interfaces, Produces:** nguồn dữ liệu `uid: prometheus`; dashboard `uid: insurbank-money-flow`; biến `GRAFANA_ADMIN_PASSWORD`.

- [ ] **Bước 1:** đọc skill `dataviz` trước khi viết JSON.
- [ ] **Bước 2: service `grafana`** trong `C`: profile `observability`, `127.0.0.1:3000:3000`, `mem_limit: 256m`, mount `provisioning` và `dashboards` chỉ đọc, không volume. Biến: `GF_SECURITY_ADMIN_PASSWORD: ${GRAFANA_ADMIN_PASSWORD:?Đặt GRAFANA_ADMIN_PASSWORD trong .env}`, `GF_USERS_ALLOW_SIGN_UP: "false"`, `GF_AUTH_ANONYMOUS_ENABLED: "false"`, `GF_ANALYTICS_REPORTING_ENABLED: "false"`. Thêm `GRAFANA_ADMIN_PASSWORD=change-me-grafana` vào `.env.example`.

  Compose kiểm biến bắt buộc của mọi service kể cả khi profile tắt, nên `make infra-up` sẽ dừng cho tới khi `.env` có biến này. Giống cách đã làm với Keycloak; phải ghi trong mô tả PR.

- [ ] **Bước 3:** provider dashboard: `type: file`, `allowUiUpdates: false`, `disableDeletion: true`, thư mục Grafana `InsurBank`.
- [ ] **Bước 4: bảy ô của Money flow**

| Ô | `expr` | Ghi chú |
| --- | --- | --- |
| Firing alerts | `max by (alertname, severity) (ALERTS{alertstate="firing"})` | `state-timeline`; không có dữ liệu thì hiện "No firing alerts" |
| Services | `up` | 1 → UP, 0 → DOWN, tên theo `job` |
| Oldest unsent event | `max by (job) (outbox_oldest_new_age_seconds)` | giây, vạch ngưỡng 60 |
| Outbox relay results | `sum by (job, result) (increase(outbox_relay_events_total[5m]))` | |
| Oldest money movement awaiting reconciliation | hai `expr` như rule `PaymentReconciliationLate`, bỏ phần so sánh | giây, vạch ngưỡng 1800 |
| Consumer lag (committed offsets) | `sum by (consumergroup, topic) (clamp_min(kafka_consumergroup_lag, 0))` | |
| Dead-letter messages | `sum by (topic) (kafka_topic_partition_current_offset{topic=~".+[.]DLT"} - kafka_topic_partition_oldest_offset{topic=~".+[.]DLT"})` | |

- [ ] **Bước 5: kiểm.** `curl -s http://127.0.0.1:3000/api/health` trả `"database": "ok"`. Mở dashboard bằng trình duyệt tích hợp: Thien đăng nhập, hoặc dùng mật khẩu test sinh trong file env của lượt thử. Expected: đủ bảy ô, không ô nào báo lỗi truy vấn. Chạy lại `MonitoringContractIT` của hai service: vẫn PASS khi đọc thêm dashboard.
- [ ] **Bước 6:** cập nhật `O/grafana/dashboards/README.md` (tiếng Anh): Money flow đã có, Claims & AI ở PR 2 và 3.
- [ ] **Bước 7: commit** `feat(infra): provision Grafana with the money flow dashboard`

### Task 7: chạy thật bốn kịch bản sự cố

**Files:**

- Create: `docs/evals/2026-12-observability-week11.md`

**Interfaces, Consumes:** toàn bộ Task 1 đến 6. Không cần Ollama. Policy chạy với `--insurbank.lapse-job.enabled=false`.

- [ ] **Bước 1: gây sự cố, ghi thời điểm gây và thời điểm cảnh báo chuyển `firing`** (hỏi `GET /api/v1/alerts` mỗi 5 giây)

| Kịch bản | Cách gây | Mong đợi |
| --- | --- | --- |
| Kafka chết | `stop kafka`, nạp seed Policy và Payment để `DuePremiumJob` phát các kỳ quá hạn của H1 | `OutboxStuck` (policy-service) trong khoảng 2 đến 3 phút sau khi có sự kiện. `start kafka` → tự tắt; mỗi kỳ đã phát có đúng một payment, số dư giảm đúng tổng các payment `SUCCEEDED` |
| Payment chết | Dừng tiến trình Payment của lượt thử | `ServiceDown` trong khoảng 1 đến 2 phút; chạy lại → tự tắt |
| Sự kiện không gửi được | Chèn một dòng `payment.outbox_event` có `event_type = 'PaymentSucceeded'`, `payload = '{}'` | Relay ghi `FAILED`; `OutboxEventFailed` bật ở lần đánh giá kế tiếp |
| DB Payment chết | `stop payment-db` | `BusinessMetricUnreadable` sau khoảng 2 phút, **không** phải `ServiceDown`. Nếu ra `ServiceDown` thì đo thời gian scrape và sửa `scrape_timeout` |

- [ ] **Bước 2:** đo RAM từng container bằng `docker stats --no-stream`; chỉnh `mem_limit` nếu sát trần.
- [ ] **Bước 3:** viết báo cáo (tiếng Việt): bảng thời gian phát hiện, kết quả Task 5, so sánh lag của client với lag đã commit, RAM. Ghi rõ phần **không** chạy thật: `PaymentReconciliationLate` chỉ có test `promtool`.
- [ ] **Bước 4:** chụp dashboard khi có sự cố, lưu ở scratchpad để dùng cho README tuần 12.
- [ ] **Bước 5:** dừng đúng các tiến trình và container mình đã chạy (`down`, không `-v`).
- [ ] **Bước 6: commit** `docs(evals): record detection times for injected failures`

### Task 8: CI, runbook, ADR, tài liệu

**Files:**

- Create: `.github/workflows/observability-ci.yml`, `docs/runbook-alerts.md`, `docs/adr/0018-tested-alert-rules-and-committed-lag.md`
- Modify: `docs/adr/README.md`, `docs/architecture.md` (mục giám sát), `CLAUDE.md`, `README.md`, `O/prometheus/prometheus.yml` (comment nếu cần)

- [ ] **Bước 1: `docs/runbook-alerts.md`.** Mỗi cảnh báo một mục `## <TênCảnhBáo>`, bốn dòng: nghĩa là gì, xem ở đâu, làm gì, **không được làm gì**. Bắt buộc có: `PaymentReconciliationLate` không tự gửi lại lệnh trừ tiền hay lệnh chi (ADR-0007, 0012); `KafkaPartitionStalled` không nhảy offset bằng tay khi chưa biết message là lệnh tiền nào; `DeadLetterReceived` phát lại sau khi sửa, vì consumer có inbox nên phát lại an toàn.
- [ ] **Bước 2: ADR-0018** theo mẫu, trạng thái Accepted, ngày 2026-12-24: (1) cảnh báo là file rule có test, chưa có Alertmanager; (2) lag đo từ offset đã commit bằng kafka-exporter; (3) consumer commit offset đầu tiên. Phương án đã cân nhắc: lấy từ mục 3 của thiết kế và `records-lag` của client.
- [ ] **Bước 3: `observability-ci.yml`**, chạy khi đổi `infra/observability/**`, `infra/docker/**`, `docs/runbook-alerts.md`, `Makefile` hoặc chính nó, cho PR và `main`, `permissions: contents: read`:
  1. `docker compose ... --env-file .env.example --profile llm --profile observability config -q`
  2. `make observability-test ENV_FILE=.env.example`
  3. mọi `dashboards/*.json` đọc được bằng `jq`, và mọi `datasource.uid` là `prometheus`
  4. mỗi `alert:` trong rule có đúng một mục `## <tên>` trong runbook
- [ ] **Bước 4: thử phá CI ở máy.** Chạy lệnh của bước 3.3 và 3.4 bằng Git Bash; đổi tạm tên một mục runbook thì lệnh 3.4 phải trả mã lỗi khác 0.
- [ ] **Bước 5: tài liệu.** `CLAUDE.md`: thêm `infra/observability`, hai lệnh Make, quy ước "một bean `ContainerCustomizer`", "đổi tên số liệu thì sửa rule". `README.md`: `make infra-up-obs`, cổng 9090 và 3000, biến mới trong `.env`.
- [ ] **Bước 6: kiểm toàn bộ**

  ```bash
  make observability-test ENV_FILE=.env.example
  mvn -B -f services/payment-service/pom.xml verify
  mvn -B -f services/policy-service/pom.xml verify
  make e2e
  ```

  Expected: tất cả xanh. `make e2e` bắt buộc vì đã đổi cấu hình Kafka. Trên máy Thien không có `make`: chạy các lệnh bên trong target.
- [ ] **Bước 7: commit** `docs(observability): add alert runbook, ADR-0018 and CI checks`

## Sau Task 8

- Review toàn nhánh bằng một reviewer mới, đưa kèm mục "Trọng tâm review".
- Hỏi Thien trước khi push và mở PR. Mô tả PR gồm: làm gì, vì sao, cách kiểm chứng, dòng `GRAFANA_ADMIN_PASSWORD` cần thêm vào `.env`, ghi chú phỏng vấn (mục 10).

## Ngoài phạm vi PR 1

- PR 2: số liệu ngân hàng, breaker, nhãn `attention`, tuổi hồ sơ, cổng 8084 của Gateway, ba rule còn lại.
- PR 3: `/metrics` của AI Service, thêm lại job scrape, ảnh và README.
