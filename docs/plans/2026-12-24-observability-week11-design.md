# Giám sát (tuần 11): Prometheus, Grafana và cảnh báo có test

- **Ngày:** 24/12/2026
- **Trạng thái:** Thien **duyệt tài liệu này ngày 24/12/2026**, gồm phương án B, cổng 8084 và các mục *Claude chọn*. Ba điểm chỉnh khi lập kế hoạch PR 1 được đánh dấu *(chỉnh khi lập kế hoạch)*.
- **Đầu vào:**
  - lời hẹn trong ADR-0005 (tuổi bản ghi `NEW` cũ nhất), ADR-0011 (consumer lag), ADR-0012 (đối soát quá 30 phút), ADR-0014 (outcome `needsAttention`), [`architecture.md`](../architecture.md) mục giám sát;
  - [báo cáo demo tuần 10](../evals/2026-12-claim-demo-week10.md): `ClaimApproved` nằm trong outbox 177,6 giây mà không có tín hiệu nào báo, chỉ thấy khi đọc DB bằng tay;
  - [danh sách dashboard dự kiến](../../infra/observability/grafana/dashboards/README.md) và `infra/observability/prometheus/prometheus.yml` (đã có 4 job scrape, chưa có container nào chạy).

## 1. Ý chính

Ba service Java đã xuất số liệu ở `/actuator/prometheus`, nhưng chưa có gì đọc chúng. Việc của phần này là dựng Prometheus và Grafana, bổ sung số liệu còn thiếu, và viết cảnh báo cho đúng những điều dự án đã hứa: **không trừ tiền hai lần, không mất sự kiện, AI kiểm toán được**.

Trọng tâm là **cảnh báo, không phải biểu đồ**. Mỗi cảnh báo là một file rule trong repo, có test chạy trong CI, và có mục hướng dẫn "thấy cảnh báo này thì làm gì". Dashboard phục vụ việc tìm nguyên nhân sau khi có cảnh báo.

Khi khảo sát có bốn chỗ mà làm theo cách thông thường sẽ ra cảnh báo **im lặng khi có sự cố**. Thiết kế dưới đây xử lý cả bốn:

| Chỗ dễ sai | Vì sao im lặng | Cách xử lý |
| --- | --- | --- |
| Consumer lag do Kafka client báo (`records-lag`) | Client tăng vị trí đọc trước rồi mới tính lag (đã xem bytecode `FetchCollector`, kafka-clients 3.9.1). Message đang bị thử lại vô hạn (ADR-0011) vẫn báo lag 0 nếu số message chờ nằm gọn trong một lần poll | Đo từ offset **đã commit** ở broker, bằng kafka-exporter (4.2) |
| Counter chỉ xuất hiện ở lần đầu tăng | `increase()` cần hai mẫu; lần `DOUBLE_PAYMENT_DETECTED` đầu tiên không được tính | Tạo sẵn counter bằng 0 khi khởi động (4.3) |
| Gauge đọc DB trả `NaN` khi DB lỗi | `NaN > 60` là sai, nên cảnh báo không bật | Thêm cảnh báo "không đọc được số liệu" (4.4) |
| Trạng thái breaker `open` | Breaker đổi qua lại giữa mở và nửa mở; không có lời gọi thì đứng ở `open` dù AI đã hồi phục | Cảnh báo theo số lời gọi **bị từ chối**, không theo trạng thái (4.4) |

## 2. Mục tiêu, không làm, phản mục tiêu

**Mục tiêu**
- Một lệnh dựng được Prometheus, Grafana, kafka-exporter; mở Grafana là thấy dashboard, không phải bấm cấu hình.
- Mọi lời hẹn cảnh báo trong ADR-0005, 0011, 0012, 0014 có rule thật và có test chứng minh rule bật, tắt đúng lúc.
- Sự cố outbox 177,6 giây của tuần 10, nếu xảy ra lại, bật cảnh báo trong khoảng 2 phút.
- AI Service có `/metrics`: thời gian gọi model, tỉ lệ đầu ra không đọc được, tỉ lệ chuyển sang model dự phòng, số token.

**Không làm lần này**
- Alertmanager và gửi thông báo (email, Slack). Portfolio không có người trực; thêm sau chỉ là cấu hình định tuyến, rule giữ nguyên.
- Gom log (Loki) và kho trace (Tempo). `traceparent` và `correlation_id` đã đi xuyên suốt nên có thể thêm sau. Lý do hoãn là RAM: máy 16 GB đang phải nhường chỗ cho Ollama.
- Triển khai lên Kubernetes: thuộc phần 3 của tuần 11. File rule và dashboard dùng lại được.

**Phản mục tiêu** (có những điều này thì coi như hỏng dù chạy được)
- Nhãn số liệu chứa định danh: số hợp đồng, CIF, token tài khoản, `claimId`, mã số thuế, số hóa đơn. Nhãn chỉ nhận giá trị từ tập đóng (enum, tên topic).
- Cảnh báo không có việc để làm. Không viết được một câu "thấy thì làm gì" thì chỉ để ở dashboard.
- Đo đạc làm hỏng luồng tiền: lỗi khi ghi số liệu không được làm hỏng lệnh trừ tiền.

## 3. Các phương án đã cân nhắc (*Thien chọn: B*)

| | A. Cảnh báo trong Grafana | **B. Rule Prometheus, chưa có Alertmanager** | C. Bộ OpenTelemetry đầy đủ |
| --- | --- | --- | --- |
| Thành phần | Prometheus + Grafana | Prometheus + Grafana + kafka-exporter | Collector + Prometheus + Tempo + Loki + Grafana |
| Cảnh báo | Soạn trên Grafana, xuất ra file | File YAML trong repo | Như B |
| Test được trong CI | Tài liệu Grafana không nêu cách kiểm rule ngoại tuyến | Có, `promtool test rules` | Như B |
| Lên Kubernetes | Phải chuyển lại | Dùng nguyên file rule | Như B, thêm 3 thành phần |
| RAM thêm | Thấp | Thấp (thêm một exporter nhỏ) | Cao, khó chạy cùng Ollama |

**Vì sao B:** rule là một phần của lời hứa "không mất sự kiện", nên phải được review và test như code. C cho thêm trace và log nhưng không giúp phát hiện thêm sự cố nào trong danh sách ADR.

## 4. Thiết kế

### 4.1 Hạ tầng (`infra/docker/docker-compose.yml`)

- Ba container trong **profile `observability`**, giống cách Ollama nằm trong profile `llm`: `make infra-up` vẫn nhẹ như cũ, `make infra-up-obs` mới bật thêm. `infra-down` và `infra-reset` phải thêm profile này, nếu không container sẽ sót lại.
- Prometheus (cổng 9090) và Grafana (cổng 3000) chỉ mở ở `127.0.0.1`. kafka-exporter không mở ra máy host.
- Giới hạn RAM ban đầu: Prometheus 256 MB, Grafana 256 MB, kafka-exporter 64 MB. Đây là số đặt trước, **đo lại khi hiện thực**. Prometheus giữ dữ liệu 7 ngày, tối đa 512 MB.
- Service chạy trên máy host, nên Prometheus gọi qua `host.docker.internal`, kèm `extra_hosts: host-gateway` để chạy được trên Linux.
- Grafana nạp nguồn dữ liệu và dashboard từ file, khóa sửa trên giao diện (`allowUiUpdates: false`), không có volume: dashboard trong repo là bản duy nhất.
- Mật khẩu Grafana lấy từ `GRAFANA_ADMIN_PASSWORD` trong `.env`; `.env.example` chỉ có chỗ trống. Tắt đăng ký và tắt vào ẩn danh.
- **Sửa kèm một lỗi có sẵn:** `kafka-init` không tạo topic `insurbank.claim.approved.v1.DLT`, trong khi Kafka local tắt tự tạo topic. Theo code, một `ClaimApproved` hỏng sẽ không chuyển được sang DLT, bị thử lại mãi và làm đứng partition chi bồi thường. Test không bắt được vì test tự tạo topic này. PR 1 tái hiện lỗi bằng chạy thật trước khi sửa.

### 4.2 Consumer lag đo từ broker

Dùng `kafka-exporter`, đọc offset đã commit của từng consumer group. Hai lợi ích so với số liệu của Kafka client: thấy được message bị thử lại vô hạn, và vẫn có số liệu khi consumer đã chết.

*(Chỉnh khi lập kế hoạch)* Exporter bỏ qua topic mà group chưa commit offset lần nào, nên message **đầu tiên** của một topic bị kẹt sẽ vô hình. Consumer của Payment và Policy vì vậy commit offset đầu tiên ngay khi được giao partition (`AssignmentCommitOption.ALWAYS`). Vị trí commit là đầu partition (`auto-offset-reset: earliest`) nên không bỏ sót message.

Cùng exporter này cho luôn số message trong các topic `.DLT`, nên không cần thêm code Java để đếm.

### 4.3 Số liệu bổ sung

**Payment**

| Số liệu | Loại | Nhãn | Dùng để |
| --- | --- | --- | --- |
| `payment.bank.calls` | Timer có histogram (mốc 50 ms đến 10 s) | `operation` = debit, credit, inquire, inquire_credit; `outcome` = approved, declined, unknown, in_progress, not_found, error | p95/p99 ngân hàng, tỉ lệ thành công, từ chối, không rõ |

Đo bằng một lớp bọc quanh `CoreBankPort` ở tầng adapter. Application không biết gì về số liệu, và adapter ngân hàng thật sau này được đo mà không phải sửa. Lớp bọc trả nguyên kết quả, ném nguyên lỗi, và **nuốt lỗi của chính việc ghi số liệu**: `BankDebitStep` coi mọi exception là `UNKNOWN`, nên một lỗi ghi số liệu sau khi ngân hàng đã trừ tiền sẽ biến kết quả thành công thành không rõ.

**Policy**

| Số liệu | Thay đổi |
| --- | --- |
| Breaker `ai-service-ocr`, `ai-service-assess`, `payment-service` | Tạo qua `CircuitBreakerRegistry` rồi gắn `TaggedCircuitBreakerMetrics` (thêm `resilience4j-micrometer`, cùng bản 2.3.0). Cấu hình breaker giữ nguyên |
| `policy.payment.results` | Thêm nhãn `attention` = true/false lấy từ `PaymentResultOutcome.needsAttention()`, và tạo sẵn mọi tổ hợp bằng 0 khi khởi động. Rule chỉ lọc `attention="true"`, nên thêm outcome mới không phải sửa rule |
| `policy.claim_submission.oldest.open.age` | Gauge mới: tuổi hồ sơ `OCR_PENDING`/`ASSESSING` lâu nhất, chỉ quét hồ sơ đang xử lý nhờ partial index có sẵn `ix_claim_submission_due`. Không cần migration |

**AI Service** (`GET /metrics`, không cần token như `/health`)

| Số liệu | Loại | Nhãn |
| --- | --- | --- |
| `ai_llm_request_duration_seconds` | Histogram, mốc 1 s đến 1.200 s vì OCR trên CPU từng mất 569 s | `operation` = vision, chat; `provider` = gemini, ollama; `outcome` = ok, unavailable, unparseable |
| `ai_llm_fallbacks_total` | Counter | `operation`, `reason` (enum có sẵn) |
| `ai_llm_tokens_total` | Counter | `operation`, `provider`, `kind` = input, output |

Đo bằng lớp bọc quanh `VisionExtractorPort` và `ChatLLMPort` ở `infrastructure`. Số token hiện chưa được đọc từ phản hồi model, nên kết quả của hai port thêm một trường tùy chọn `usage`, mặc định `None`.

**Gateway:** không thêm số liệu, dùng `http_server_requests` có sẵn. Riêng cổng thì cần đổi: Gateway là cửa ra Internet nhưng đang mở `/actuator/prometheus` không cần token trên chính cổng 8080. *Claude chọn:* chuyển actuator của Gateway sang cổng quản trị riêng **8084**. Policy, Payment, AI không hướng ra ngoài nên giữ nguyên; Kubernetes sẽ chặn thêm bằng NetworkPolicy.

### 4.4 Cảnh báo (`infra/observability/prometheus/rules/insurbank.yml`)

| Cảnh báo | Điều kiện | Mức | Căn cứ |
| --- | --- | --- | --- |
| `ServiceDown` | Không scrape được trong 1 phút | critical | Pod chết, hoặc DB treo làm scrape quá hạn |
| `OutboxStuck` | Bản ghi `NEW` cũ nhất > 60 s, kéo dài 1 phút | critical | ADR-0005. Sự cố 177,6 s sẽ bật ở khoảng giây 120 |
| `OutboxEventFailed` | Có sự kiện chuyển `FAILED` trong 1 giờ *(chỉnh khi lập kế hoạch: 10 phút quá ngắn khi chưa có thông báo)* | critical | Sự kiện sẽ không tự gửi lại |
| `PaymentReconciliationLate` | Payment hoặc lệnh chi chờ đối soát > 30 phút | critical | ADR-0012 |
| `PaymentNeedsAttention` | `attention="true"` tăng trong 1 giờ *(chỉnh khi lập kế hoạch PR 2, cùng lý do với `OutboxEventFailed`)* | critical | ADR-0014: khách có thể đã bị trừ hai lần, cần hoàn tiền |
| `KafkaPartitionStalled` | Còn lag nhưng offset đã commit đứng yên, kéo dài 5 phút | critical | ADR-0011: một message lỗi chặn cả partition |
| `DeadLetterReceived` | Topic `.DLT` có message mới trong 1 giờ | critical | ADR-0011: phải đọc và phát lại bằng tay |
| `BusinessMetricUnreadable` | Một gauge nghiệp vụ là `NaN` trong 2 phút | warning | Không có nó, ba cảnh báo dùng gauge sẽ im khi DB lỗi |
| `CircuitBreakerRejecting` | Breaker từ chối lời gọi trong 5 phút gần nhất, kéo dài 1 phút | warning | Hồ sơ mới bị trả 503, hoặc thẩm định bị hoãn |
| `ClaimSubmissionWaiting` | Hồ sơ đang xử lý cũ nhất > 30 phút | warning | OCR trên CPU mất khoảng 10 phút, 30 phút là bất thường |

- Nhiều pod cùng đọc một DB nên gauge được gộp bằng `max`, tránh một sự cố báo nhiều lần.
- Không cảnh báo theo tỉ lệ lỗi của LLM: lưu lượng quá ít, một lỗi đã là 100%. Hậu quả của lỗi AI đã lộ ra ở hai cảnh báo cuối bảng; tỉ lệ để ở dashboard. *(Chỉnh 25/12: chỉ đúng khi AI Service chết. Mọi model chết mà AI Service còn sống thì hồ sơ thành `FAILED` sau khoảng 3 phút và không cảnh báo nào bật; xem Lượt 3 của báo cáo. Đã thêm `ClaimSubmissionFailed`, xem [thiết kế bổ sung](2026-12-25-claim-failed-alert-design.md).)*
- Mỗi cảnh báo trỏ tới một mục trong `docs/runbook-alerts.md`: nghĩa là gì, xem ở đâu, làm gì, **không được làm gì** (VD không tự gửi lại lệnh trừ tiền khi trạng thái là `UNKNOWN`).

### 4.5 Dashboard

*Claude chọn:* hai dashboard thay vì bốn như README dự kiến, vì độ trễ outbox và consumer lag chỉ có nghĩa khi đặt cạnh dòng tiền. Tiêu đề viết bằng tiếng Anh vì ảnh sẽ vào README cho nhà tuyển dụng.

1. **Money flow:** cảnh báo đang bật; kết quả gọi ngân hàng; p95/p99; tuổi payment và lệnh chi chờ đối soát; tuổi outbox; lag theo group; số message DLT; kết quả cần người xử lý.
2. **Claims & AI:** hồ sơ xử lý theo kết quả; tuổi hồ sơ chờ lâu nhất; trạng thái ba breaker và số lời gọi bị từ chối; thời gian gọi model; tỉ lệ không đọc được; số lần chuyển model dự phòng; token.

## 5. Kiểm chứng

| Lớp | Chứng minh điều gì |
| --- | --- |
| `promtool test rules` | Mỗi cảnh báo có ít nhất một ca bật và một ca không bật. Riêng outbox dùng số thật: chuỗi tăng tới 177,6 s phải bật, chuỗi đỉnh 3,8 s (sau khi sửa) không được bật. Có ca gauge `NaN` và ca lần đầu tăng của counter tạo sẵn |
| Unit test Java, Python | Lớp bọc trả nguyên kết quả và ném nguyên lỗi; nhãn đúng cho mọi nhánh kết quả; ghi số liệu lỗi không làm hỏng lời gọi |
| IT từng service | Endpoint số liệu có **đúng tên** mà rule và dashboard dùng. Đổi tên số liệu mà quên sửa rule thì CI đỏ |
| IT Gateway | Cổng 8080 không còn `/actuator/prometheus`; cổng 8084 có |
| IT Payment với Kafka | Message lỗi tạm thời bị thử lại: offset đã commit đứng yên, lag theo offset đã commit lớn hơn 0 |
| CI `observability-ci.yml` | `promtool check config`, `check rules`, `test rules`; JSON dashboard hợp lệ; `docker compose config` hợp lệ với mọi profile |
| Chạy thật, không cần Ollama | Dừng Kafka → `OutboxStuck` bật, chạy lại → tự tắt. Dừng Payment → `ServiceDown`. Gửi một `ClaimApproved` hỏng → `DeadLetterReceived`. Dừng AI rồi nộp hồ sơ → `CircuitBreakerRejecting`. Ghi thời gian phát hiện vào báo cáo, chụp dashboard cho tuần 12 |

## 6. Giới hạn còn lại

- Prometheus chết thì không ai báo. Production cần Alertmanager kèm một cảnh báo "luôn bật" để hệ thống bên ngoài biết nó còn sống.
- Số liệu lấy mẫu 15 giây một lần: sự cố ngắn hơn có thể không thấy. Nguồn sự thật về tiền vẫn là DB và đối soát, không phải Prometheus.
- `ServiceDown` cũng bật khi chạy demo thiếu một service. Chấp nhận được ở local.
- `KafkaPartitionStalled` cần tối thiểu 5 phút mới bật, đổi lại không báo nhầm khi group đang rảnh vừa nhận message mới.

## 7. Chia PR

| PR | Nội dung | Có ích ngay |
| --- | --- | --- |
| 1 | Profile `observability`, sửa topic DLT thiếu, commit offset đầu tiên, tạm bỏ job scrape AI tới PR 3 *(chỉnh khi lập kế hoạch)*, rule trên số liệu **đã có** (`ServiceDown`, `OutboxStuck`, `OutboxEventFailed`, `PaymentReconciliationLate`, `KafkaPartitionStalled`, `DeadLetterReceived`, `BusinessMetricUnreadable`), CI, runbook, dashboard Money flow bản đầu, ADR-0018 | Xong lời hẹn của ADR-0005, 0011, 0012 |
| 2 | Số liệu Java (ngân hàng, breaker, `attention`, tuổi hồ sơ), cổng quản trị Gateway, ba rule còn lại, dashboard Claims | Xong lời hẹn của ADR-0014 |
| 3 | `/metrics` của AI Service, phần AI trong dashboard, báo cáo chạy thật, README | Đủ ảnh và số liệu cho tuần 12 |

ADR-0018 ghi hai quyết định: cảnh báo là file rule có test, và lag đo từ offset đã commit.

## 8. Để lại cho người hiện thực

- Bản image cụ thể: chốt khi lập kế hoạch, ghim số bản, không dùng `latest`.
- Bố cục từng ô trong dashboard.
- Spring Security WebFlux có áp dụng cho cổng quản trị riêng hay không: kiểm bằng IT trước, không giả định.

## 9. Thien đã quyết (24/12/2026)

1. Phương án **B**: rule Prometheus có test, chưa có Alertmanager.
2. Chuyển actuator của Gateway sang cổng **8084** ngay ở PR 2, vì đây là endpoint không cần token trên cổng công khai.

## 10. Ghi chú phỏng vấn

- **Vì sao không dùng consumer lag có sẵn của Kafka client?** Client tính lag theo vị trí đã đọc, không phải đã commit. Khi một message bị thử lại mãi, client vẫn có thể báo 0. Đo từ offset đã commit ở broker mới thấy partition đứng, và vẫn thấy khi consumer đã chết.
- **Làm sao biết cảnh báo hoạt động trước khi có sự cố?** Rule có unit test bằng `promtool`, dùng lại số liệu của sự cố thật (outbox 177,6 giây). Sau đó gây lỗi thật ở local và đo thời gian phát hiện.
- **Vì sao cảnh báo theo số lời gọi bị từ chối thay vì trạng thái breaker?** Breaker đổi qua lại giữa mở và nửa mở nên cảnh báo theo trạng thái sẽ chập chờn, còn khi không có lời gọi thì nó đứng ở `open` dù hệ thống kia đã hồi phục. Lời gọi bị từ chối mới là ảnh hưởng thật tới người dùng.
