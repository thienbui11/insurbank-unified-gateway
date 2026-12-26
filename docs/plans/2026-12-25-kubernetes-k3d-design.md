# Kubernetes tuần 11: bốn service trên k3d, hạ tầng ở Docker Compose

- **Ngày:** 25/12/2026
- **Trạng thái:** Thien chọn phương án A và duyệt thiết kế ngày 25/12/2026.
- **Liên quan:** [ADR-0005](../adr/0005-transactional-outbox-inbox.md) (outbox), [ADR-0006](../adr/0006-idempotency-and-locking.md) (chống trừ trùng), [ADR-0012](../adr/0012-payment-reconciliation.md) (đối soát), [ADR-0020](../adr/0020-producers-write-with-their-own-schema.md) (đăng ký schema trước khi chạy pod mới). Thêm ADR-0021.

## 1. Vấn đề

Repo nói tới Kubernetes ở README nhưng chưa có manifest nào. Ba điều quan trọng nhất của dự án mới được chứng minh bằng hai tiến trình Java trên một máy, chưa bằng cách hệ thống thật sự được cập nhật và bị hỏng:

- Cập nhật phiên bản khi đang thu phí có trừ tiền hai lần không?
- Bản mới bị lỗi thì khách có bị ảnh hưởng không, quay lui thế nào?
- Pod chết đúng lúc đang gọi ngân hàng thì kỳ phí đó ra sao?

## 2. Mục tiêu và giới hạn

Mục tiêu:

1. Một lệnh dựng cụm và triển khai bốn service theo đúng thứ tự: đăng ký schema, migration, rồi mới tới pod.
2. Bốn kịch bản ở mục 7 chạy tự động trên GitHub, sai một đồng hoặc mất một sự kiện thì đỏ.
3. Mọi pod chạy không có quyền root, và cổng nội bộ không gọi được từ nơi không được phép.

Không làm: đưa Postgres, Kafka, Redis, Keycloak vào cụm; Helm; đẩy image lên registry; TLS và Ingress; Prometheus trong cụm; chạy AI bằng mô hình thật trong CI. Demo bồi thường đủ luồng vẫn theo runbook hiện có.

## 3. Các phương án

| | **A. Service trong k3d, hạ tầng ở Compose** (Thien chọn) | B. Tất cả trong k3d | C. Chỉ viết manifest |
| --- | --- | --- | --- |
| Được | Chỉ viết manifest cho phần của mình, giống cách ngân hàng để dữ liệu ngoài cụm | Cả hệ thống nằm một chỗ | Rẻ nhất |
| Mất | Phải nối mạng giữa cụm và Compose | Bảo trì cấu hình thứ hai cho 7 thành phần hạ tầng | Không chứng minh được gì |

## 4. Cụm và cách nối với hạ tầng

```text
Trình duyệt ──8080──▶ Gateway x1 ──▶ Policy x2 ──▶ AI x1        ┐
                          │             │                       │ k3d, 1 node
                          └─────────────┴──▶ Payment x2         ┘
                                  │
                                  │ cùng một mạng Docker
                                  ▼
Trình duyệt ──9000──▶ Keycloak, Kafka, Schema Registry,         ┐ Docker
   (đăng nhập)        Redis, Postgres x3                        ┘ Compose
```

- **k3s `v1.35.2-k3s1`, một node.** Bản mặc định của k3d 5.8.3 là 1.31 đã cũ; 1.35 vẫn dùng được với `kubectl` 1.34 trên máy Thien. Tắt Traefik, ServiceLB, metrics-server và local-storage vì không dùng, để giảm RAM.
- **Hạ tầng dùng lại `docker-compose.yml`**, thêm `docker-compose.k8s.yml` với project riêng `insurbank-k8s` và dữ liệu trong bộ nhớ, giống cách chạy thử image. Không đụng vào dữ liệu của `make infra-up`, nhưng dùng chung cổng 8085 và 9000 nên không chạy cùng lúc được.
- **Pod gọi hạ tầng qua Service không có selector.** Mỗi thành phần có một Service (`payment-db`, `kafka`, `keycloak`...) và một EndpointSlice trỏ tới IP của container, do script triển khai đọc từ Docker rồi ghi vào. Đây là cách Kubernetes dành cho database ở ngoài cụm. Tên giống hệt trong Compose nên địa chỉ Kafka tự quảng bá (`kafka:29092`) dùng được ngay.
  - k3d cũng tự thêm tên container vào DNS, nhưng tài liệu chỉ nói tới tên container, không nói tới tên service của Compose. Không dựa vào đó.
  - Container hạ tầng khởi động lại thì có thể đổi IP: chạy lại lệnh triển khai là cập nhật.
- **Trình duyệt vào Gateway qua NodePort**, k3d nối cổng 8080 của máy vào đó. Gateway đã là cửa vào duy nhất nên không thêm Ingress.

### 4.1. Địa chỉ Keycloak

Token ghi địa chỉ nơi phát hành và service từ chối token nếu địa chỉ khác cấu hình, nên trình duyệt và pod phải dùng **cùng một địa chỉ**. `localhost:9000` không được, vì trong pod `localhost` là chính pod đó.

Dùng `http://keycloak.localhost:9000`:

- Trình duyệt tự hiểu mọi tên `*.localhost` là máy đang chạy, không phải sửa file hosts.
- Trong pod, `hostAliases` trỏ tên này tới Service `keycloak`. Service có ClusterIP cố định trong dải dành cho IP tĩnh và nối cổng 9000 vào cổng 8080 của container.

Cách khác là tách địa chỉ cho pod và cho trình duyệt. Gateway khi đó phải khai tay từng endpoint của Keycloak và mất endpoint đăng xuất, nên không chọn.

## 5. Manifest

```text
infra/k8s/
├── k3d.yaml              # cụm
├── base/                 # namespace, 4 Deployment + Service, NetworkPolicy, Service của hạ tầng
├── jobs/                 # migration của Policy, Payment, AI; nạp điều khoản cho AI
├── overlays/dev/         # mỗi service 1 pod, cho máy Thien
├── overlays/ci/          # Payment và Policy 2 pod, rút ngắn chu kỳ các job
└── deploy.py             # thứ tự triển khai (mục 6)
```

Dùng Kustomize có sẵn trong `kubectl`, không cài thêm gì. `staging` trong README cũ đổi thành `ci`, vì đó là nơi nó thật sự chạy.

| Điểm | Quyết định | Vì sao |
| --- | --- | --- |
| Số pod | Payment, Policy 2; AI, Gateway 1 | Hai pod để cập nhật và mất pod không làm ngừng thu phí, không phải để nhanh hơn. Gateway giữ phiên đăng nhập trong bộ nhớ. Muốn hơn một pod phải chuyển phiên sang Redis |
| Tự tăng số pod (HPA) | **Bỏ** | Topic có 3 partition và mỗi pod đã đọc đủ 3. Mỗi pod mở 20 kết nối DB, 5 pod là chạm giới hạn 100 mặc định của Postgres. Tăng pod theo CPU không thu phí nhanh hơn mà có thể làm cạn kết nối |
| PodDisruptionBudget | **Bỏ** | Chỉ có tác dụng khi rút node, cụm này có một node nên không kiểm chứng được. README ghi là việc cần thêm ở production |
| Tag image | Theo nội dung image, không dùng `latest` | Image đổi thì Kubernetes mới thay pod, và quay lui mới về đúng bản cũ |
| Cập nhật | `maxSurge: 1`, `maxUnavailable: 0` | Pod mới sẵn sàng rồi mới tắt pod cũ. Bản lỗi không bao giờ thay được bản đang chạy |
| Probe | `startup`, `readiness`, `liveness` riêng | `liveness` không hỏi DB hay Kafka: DB sập thì khởi động lại pod không giúp gì |
| Tắt pod | `preStop` chờ 5 giây, tổng 60 giây | Service đã bật tắt êm với hạn 30 giây; mặc định của Kubernetes cũng 30 giây nên sẽ cắt ngang |
| RAM | Có giới hạn; CPU chỉ đặt mức yêu cầu | Giới hạn CPU làm Java khởi động rất chậm |
| `enableServiceLinks` | `false` | Có Service tên `redis` thì Kubernetes tự đặt biến `REDIS_PORT=tcp://...`, trùng tên biến mà service đang đọc |

### 5.1. Cấu hình riêng của Payment và AI

Payment cố ý không khởi động nếu thiếu ngân hàng, và ngân hàng giả chỉ có ở profile `local`. Vì vậy pod chạy profile `local`, nhưng ghi đè hai thứ bằng tham số dòng lệnh, giống `tests/e2e`:

- `auto.register.schemas=false`. Để nguyên thì Payment tự đăng ký schema và che mất lỗi quên đăng ký.
- Log ở mức `INFO`.

Policy chạy profile mặc định.

AI chạy chế độ `ollama` mà không có Ollama, giống lúc chạy thử image: service nạp đủ prompt, bảng giá và báo khỏe, nhưng không đọc được hóa đơn. Phần chứng minh của bước này là thu phí, không phải bồi thường.

### 5.2. Bảo mật

- Namespace đặt `pod-security.kubernetes.io/enforce: restricted`. Kubernetes từ chối mọi pod chạy root, xin thêm quyền hoặc thiếu seccomp, không cần tin vào việc đọc từng manifest.
- Bốn Dockerfile đổi sang `USER 10001`. Hiện ghi `USER app` bằng tên, và Kubernetes từ chối vì không biết tên đó có phải root không.
- Ổ đĩa của container chỉ đọc, trừ `/tmp`.
- Mỗi service có Secret riêng, chỉ gồm giá trị nó cần, do script tạo từ `.env`. Không có secret nào trong repo.
- NetworkPolicy: mặc định chặn mọi kết nối vào, rồi mở từng đường.

| Vào | Từ |
| --- | --- |
| Gateway 8080 | Mọi nơi |
| Policy 8081 | Gateway |
| Payment 8082 | Gateway, Policy |
| AI 8083 | Policy |
| Gateway 8084 (số liệu nội bộ) | Không ai; probe của node vẫn được |

Chưa chặn chiều ra: hạ tầng nằm ngoài cụm nên phải liệt kê theo IP, mà IP của Compose thay đổi. README ghi rõ.

**Phát hiện khi đọc cấu hình Gateway, chưa thử:** route `/api/payment/**` bỏ hai đoạn đầu rồi chuyển tiếp mọi thứ còn lại. Người đã đăng nhập có vẻ gọi được `/api/payment/actuator/prometheus`, tức đọc số liệu nội bộ của Payment; Policy tương tự. NetworkPolicy không chặn được vì đây là đường hợp lệ từ Gateway. PR 1 viết test tái hiện trước; đúng thì chặn `/api/*/actuator/**` ở Gateway.

## 6. Thứ tự triển khai

`make k8s-deploy` gọi `deploy.py`. Bước nào lỗi thì dừng ở đó, pod đang chạy không bị đụng tới.

1. **Đăng ký schema.** `contracts/register.py` gửi bốn file `.avsc` cho từng topic và `.DLT` (8 subject). Chạy lại không tạo version mới, không xóa version cũ.
2. **Migration**, mỗi service một Job, chạy từ đúng image sắp triển khai, rồi nạp điều khoản hợp đồng cho AI.
3. **Rollout** bốn Deployment, chờ sẵn sàng. Quá hạn thì in log và báo lỗi.

**Vì sao migration là Job riêng.** Hiện Flyway chạy lúc service khởi động. Hai pod Payment cùng khởi động trên DB trống có thể khóa chéo nhau ở lệnh tạo index `CONCURRENTLY`; `tests/e2e` đã gặp và phải khởi động lần lượt. Migration dài còn có thể bị startup probe giết giữa chừng.

- Payment và Policy thêm một lớp `MigrateDatabase` nhỏ: chỉ nạp cấu hình DB và Flyway, chạy xong thì thoát. Dùng chung `application.yml` nên không lặp cấu hình.
- Pod trong cụm đặt `spring.flyway.enabled=false`. Quên chạy migration thì `ddl-auto: validate` làm pod không khởi động, thay vì chạy trên schema sai.
- Chạy trên máy và `tests/e2e` giữ nguyên như cũ.

**Quay lui** là `kubectl rollout undo`, chỉ đổi code, không lùi DB. Vì vậy migration phải tương thích với bản code liền trước: thêm cột trước, bỏ cột ở bản sau. Đây là quy tắc ghi trong ADR, phần này chưa có kiểm tra tự động.

Bảng giá và điều khoản hợp đồng thành ConfigMap. Thư mục chứa chúng có `kustomization.yaml` riêng, theo khuyến nghị của Kustomize, thay vì tắt lớp kiểm tra đọc file ngoài thư mục.

## 7. Kịch bản kiểm chứng

`infra/k8s/check.py` chạy sau khi triển khai, ở overlay `ci`.

**Kiểm nhanh**

- Lấy token từ Keycloak, gọi Payment qua Gateway và nhận kết quả. Một lần gọi này chứng minh địa chỉ Keycloak, NodePort và đường Gateway tới Payment đều đúng.
- Từ pod AI gọi Payment và từ pod Policy gọi cổng 8084 của Gateway phải bị chặn; từ pod Policy gọi AI phải được. Có ca được phép để biết "bị chặn" không phải do mạng hỏng.

**Bốn kịch bản về tiền** (kịch bản 4 thêm ngày 26/12/2026, sau khi review thấy ba kịch bản đầu không thử lúc tiền đã trừ)

| | Làm gì | Phải thấy |
| --- | --- | --- |
| 1. Cập nhật | Thêm kỳ phí đến hạn đều đặn trong suốt lúc thay toàn bộ pod Payment và Policy | Có lệnh trừ tiền diễn ra cả trước, trong và sau lúc các pod cũ tắt; thu phí không đứng quá 30 giây |
| 2. Bản lỗi | Triển khai cấu hình trỏ sai DB, vẫn thêm kỳ phí, rồi `rollout undo` | Hai pod cũ luôn sẵn sàng, thu phí không đứng quá 30 giây |
| 3. Pod chết | Khóa các tài khoản ở ngân hàng giả để lệnh trừ tiền bị treo, chờ payment sang `PROCESSING`, giết tiến trình Java bằng `SIGKILL` từ node, rồi mở khóa. Ngân hàng giả chỉ chờ khóa 5 giây nên phải giết trong khoảng đó | Có ít nhất một payment bị bỏ dở ở `PROCESSING` và được đối soát chốt |
| 4. Pod chết sau khi trừ tiền | Khóa bảng outbox để ngân hàng trừ tiền xong mà Payment không ghi được kết quả (kết quả và sự kiện nằm trong cùng một transaction), giết mọi tiến trình Payment, rồi mở khóa | Có ít nhất một kỳ đã bị trừ tiền mà chưa được ghi; đối soát hỏi ngân hàng và ghi nhận, không thu lại |

Kịch bản 3 giết từ node vì `kubectl delete --force` vẫn cho pod một khoảng tắt êm ngắn. Nó cũng mất khoảng ba phút: lệnh trừ tiền có hạn 2 phút, trước đó đối soát không được kết luận là ngân hàng chưa nhận. Các khoảng chờ còn lại (đối soát, thu lại) được rút ngắn ở overlay `ci`.

Sau mỗi kịch bản, kiểm trên cả hai DB và Kafka:

- Mọi kỳ phí đã thêm đều `PAID`, mỗi kỳ có đúng một payment `SUCCEEDED`.
- Ngân hàng có đúng một bút toán nợ cho mỗi kỳ, số dư giảm đúng một kỳ phí.
- Outbox của cả hai service không còn dòng chờ hay lỗi, topic `.DLT` trống.

**Bài kiểm phải đỏ được.** Khi làm, thử phá từng thứ một lần và ghi kết quả vào PR: bỏ bước đăng ký schema; bỏ NetworkPolicy; trả Dockerfile về `USER app`; thêm tay một bút toán nợ thứ hai.

### 7.1. Kết quả đo

Máy của Thien, overlay `ci`, Gateway và AI tắt trong lúc chạy kịch bản. Năm lượt liên tiếp trên cùng một cụm, ngày 26/12/2026:

| | Lượt 1 | Lượt 2 | Lượt 3 | Lượt 4 | Lượt 5 |
| --- | --- | --- | --- | --- | --- |
| 1. Từ lúc pod cũ đầu tiên tắt tới pod cuối (giây) | 73 | 119 | 72 | 84 | 53 |
| 1. Lệnh trừ tiền trước / trong / sau | 19 / 36 / 4 | 22 / 45 / 3 | 23 / 34 / 3 | 21 / 34 / 6 | 17 / 30 / 4 |
| 1. Thu phí lặng lâu nhất (giây) | 4 | 7 | 5 | 6 | 3 |
| 2. Bản lỗi tồn tại (giây) | 24 | 48 | 23 | 31 | 25 |
| 2. Lệnh trừ tiền trong lúc đó | 13 | 18 | 13 | 14 | 13 |
| 2. Thu phí lặng lâu nhất (giây) | 2 | 4 | 2 | 3 | 3 |
| 3. Lệnh bị bỏ dở, tiền chưa trừ | 2 | 2 | 2 | 2 | 2 |
| 3. Đối chiếu sổ xong sau (giây) | 139 | 137 | 135 | 135 | 134 |
| 4. Kỳ đã trừ tiền mà chưa ghi | 3 | 3 | 3 | 3 | 3 |
| 4. Đối chiếu sổ xong sau (giây) | 57 | 51 | 55 | 49 | 48 |

Cả 20 lần đều đạt; ở kịch bản 2, hai pod Payment luôn sẵn sàng. Mỗi lượt mất 6 đến 8 phút, Docker dùng 5,1 đến 5,2 trong 7,8 GB.

Phá thử, mỗi thứ một lần:

| Làm hỏng | Bước kiểm báo |
| --- | --- |
| Thêm tay một bút toán nợ thứ hai | Nêu đúng tài khoản, 2 bút toán thay vì 1 (thử riêng phần đối chiếu sổ) |
| `maxUnavailable: 1` ở Payment | 0/1 pod sẵn sàng, pod đang phục vụ bị thay, không thu được kỳ nào (thử ở overlay `dev`) |
| Tắt job đối soát | Một kỳ kẹt ở `COLLECTING` sau 360 giây |
| Ngân hàng quên lệnh đã trừ, nên đối soát tưởng là chưa trừ | Nêu đúng 3 tài khoản bị trừ hai lần |

Một vòng 5 lượt trước đó đỏ ở kịch bản 1 cả 5 lần và ở kịch bản 2 một lần, đều vì `kubectl` báo `TLS handshake timeout`, sổ không sai. Hai JVM cùng khởi động đẩy tải lên 10,5 trên 8 nhân, nên kết nối mới tới API của cụm bị bỏ sau 10 giây. Đã sửa bằng cách không hỏi cụm liên tục trong lúc thay pod, và chỉ chạy lại lệnh `kubectl` khi nó chưa tới được cụm.

Trên GitHub, trước khi có kịch bản: build image và dựng cụm 2 phút 42 giây, triển khai 84 giây, kiểm nhanh 7 giây. Sau khi triển khai đủ sáu pod, máy dùng 5,2 trong 16 GB RAM và còn trống 74 GB ổ đĩa, nên không cần xóa image trong Docker.

## 8. Chạy ở đâu

**GitHub** là nơi chạy chính. Máy miễn phí cho repo công khai có 4 CPU, 16 GB RAM, 14 GB ổ đĩa. Workflow `k8s-ci.yml` chạy khi sửa `infra/k8s`, `infra/docker`, `infra/keycloak`, `contracts/events`, Dockerfile, migration hoặc `application*.yml`. Sửa code nghiệp vụ thường thì không chạy, vì `tests/e2e` đã phủ. Ước tính 15 đến 20 phút, sẽ đo ở PR đầu tiên.

**Máy Thien** là tùy chọn, dùng overlay `dev`: `make k8s-up`, `make k8s-deploy`, `make k8s-down`. Ước tính 5,5 đến 6 GB RAM, trong khi Docker được tối đa 7,6 GB và đang chạy nhiều extension khác. Cần đóng Chrome trước.

Rủi ro:

| Rủi ro | Xử lý |
| --- | --- |
| Pod không tới được container của Compose, hoặc `hostAliases` không có tác dụng với thư viện mạng của Gateway | Thử đầu tiên, trước khi viết phần còn lại. Hỏng thì báo Thien và chọn lại cách nối |
| Hết 14 GB ổ đĩa trên GitHub vì image nằm ở cả Docker lẫn k3d | Đo ở lần chạy đầu. Thiếu thì xóa bản trong Docker sau khi nạp vào cụm |
| Kịch bản lúc xanh lúc đỏ | Chờ theo trạng thái, không theo số giây cố định. Chạy lặp 5 lần trước khi mở PR 2 |

## 9. Chia PR

1. **Chạy được:** Dockerfile UID số, `MigrateDatabase`, `contracts/register.py`, manifest, `deploy.py`, kiểm nhanh, NetworkPolicy, `k8s-ci.yml`, lỗi `/actuator` qua Gateway nếu có thật, ADR-0021, README, `CLAUDE.md`.
2. **Chứng minh:** bốn kịch bản về tiền, kết quả đo, README và câu chuyện phỏng vấn.

PR 2 cần PR 1.

## 10. Câu hỏi phỏng vấn

- **Vì sao database không ở trong Kubernetes?** Service không giữ trạng thái thì thay pod lúc nào cũng được, còn database cần sao lưu, chuyển đổi dự phòng và ổ đĩa bền. Ngân hàng thường có đội và hạ tầng riêng cho phần đó.
- **Vì sao không bật tự tăng số pod?** Nút thắt là số partition và số kết nối DB, không phải CPU. Tăng pod chỉ thêm tranh chấp.
- **Pod chết sau khi gửi lệnh trừ tiền thì sao?** Payment đã được ghi `PROCESSING` trước khi gọi ngân hàng. Job đối soát hỏi ngân hàng về lệnh đó, không gửi lại; chỉ khi lệnh chắc chắn hết hạn mà ngân hàng không có thì mới thu lại.
