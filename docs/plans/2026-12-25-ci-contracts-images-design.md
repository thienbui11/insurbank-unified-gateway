# CI tuần 11: kiểm hợp đồng sự kiện hai chiều và chạy thử image

- **Ngày:** 25/12/2026
- **Trạng thái:** Thien chọn phương án B và duyệt thiết kế ngày 25/12/2026.
- **Liên quan:** [ADR-0001](../adr/0001-monorepo-polyglot-microservices.md) (mỗi service một pipeline), [ADR-0004](../adr/0004-avro-schema-registry.md) (Avro, việc kèm theo của tuần 11). Thêm ADR-0019 thay mức tương thích của ADR-0004.

## 1. Vấn đề

CI hiện tại có hai chỗ xanh giả. Cả hai đã thử thật ngày 25/12/2026.

**Hợp đồng sự kiện.** CI chỉ kiểm file `.avsc` đọc được. Mức BACKWARD mà ADR-0004 chọn cũng không đủ. Thử trên `PaymentSucceeded` bằng Avro Java 1.12.0, bản các service đang dùng:

| Thay đổi | BACKWARD | FORWARD | Hậu quả |
| --- | --- | --- | --- |
| Xóa field bắt buộc `bankReference` | Cho qua | Chặn | Consumer bản cũ không đọc được message mới |
| `amount` từ `decimal(19,2)` sang `decimal(19,0)` | Cho qua | Cho qua | Gửi 500.000 đồng, consumer bản cũ đọc thành 5.000 đồng |

BACKWARD chỉ an toàn khi mọi consumer nâng cấp trước producer. Ở đây điều đó không làm được: Payment và Policy vừa gửi vừa nhận sự kiện của nhau, và lúc rolling deploy thì pod cũ, pod mới chạy cùng lúc.

**Image.** Bốn service có Dockerfile nhưng CI chưa từng build. Image của AI Service build được mà không khởi động được (thiếu bảng giá) và không chạy migration được (thiếu `alembic`).

## 2. Mục tiêu và giới hạn

Mục tiêu:

1. PR làm hỏng hợp đồng với bản trên `main`, theo bất kỳ chiều nào, thì CI đỏ và nói rõ field nào, vì sao.
2. PR làm image không khởi động được với hạ tầng thật thì CI đỏ, kèm log của container.
3. Chạy lại được cả hai trên máy bằng một lệnh.

Không làm trong phần này: đẩy image lên registry, quét lỗ hổng, đăng ký schema lên Registry chạy lâu dài, Kubernetes.

## 3. Các phương án

| | A. Tối thiểu | **B. Chặt và chạy thử** (Thien chọn) | C. B và phát hành |
| --- | --- | --- | --- |
| Avro | Registry thật, BACKWARD | So với `main` cả hai chiều, kèm kiểu dữ liệu | Như B |
| Image | Chỉ build | Build rồi khởi động | Như B, đẩy lên GHCR |
| Mất | Lọt cả các lỗi ở mục 1 | Thêm ADR, CI lâu hơn | Image công khai, CI cần quyền ghi |

Hai điểm khác với lúc trình phương án, vì thử thật cho kết quả khác:

- **Không bật Kafka khi chạy thử image.** Payment báo `UP` cả khi không có Kafka, nên bật Kafka không chứng minh thêm gì. `tests/e2e` đã chạy jar của Payment và Policy với Kafka và Registry thật.
- **Bảng giá được mount vào container, không đóng vào image** (mục 5.2).

## 4. Phần 1: kiểm hợp đồng sự kiện

### 4.1. Luật

`contracts/check.py`, chỉ dùng thư viện chuẩn của Python. So từng file trong `contracts/events/` với bản trên `origin/main`:

| # | Bị chặn | Vì sao |
| --- | --- | --- |
| 1 | Field mới không có `default` | Consumer mới không đọc được message cũ |
| 2 | Xóa field không có `default` (đổi tên cũng là xóa rồi thêm) | Consumer cũ không đọc được message mới |
| 3 | Đổi `type` của field đang có, gồm `logicalType`, `precision`, `scale` | Đọc sai số tiền, ngày, id mà không báo lỗi |
| 4 | Bỏ `default` của field đang có | Message cũ hơn, còn trong topic, có thể thiếu field đó |
| 5 | Đổi `name` hoặc `namespace` của record | Consumer không khớp được kiểu |
| 6 | Xóa hoặc đổi tên file `.avsc` | Topic còn người dùng mà mất hợp đồng |
| 7 | Thêm, bỏ hay đổi chỗ field ở giữa (thêm sau khi review) | Producer bản cũ ghi theo vị trí vào schema mới nhất: gửi sai giá trị hoặc không gửi được (ADR-0019) |

Kèm bốn luật không cần so với `main`, đang nằm trong hook `post_edit.py`: là `record`, đúng namespace, có `eventId` và `occurredAt`, field tiền là `decimal(19,2)`.

Luật 1, 2, 3 và 5 gộp lại chặt hơn mức FULL (đúng cả BACKWARD lẫn FORWARD) của Avro, vì FULL chỉ so kiểu gốc nên bỏ qua `scale`. Thay đổi thật sự cần phá vỡ thì tạo schema và topic `.v2` như ADR-0004. Khi ngừng hẳn một topic, xóa file và thêm tên vào `RETIRED` trong `check.py` ở cùng PR.

### 4.2. Vì sao tự viết

| Cách | Vì sao không chọn |
| --- | --- |
| Schema Registry thật trong CI, mức FULL | Không thấy lỗi `scale`; phải bật Kafka và Registry chỉ để so hai file |
| Thư viện `avro` của Python | Cũng không thấy lỗi `scale`; hook chỉ chạy bằng thư viện chuẩn nên sẽ có hai bộ luật |

Tự viết thì hook trên máy và CI gọi **cùng một** bộ luật. Hook sẽ bắt thêm luật 2, 4 và 5. Luật 6 chỉ CI thấy, vì hook chỉ chạy khi một file được sửa.

### 4.3. Không được xanh giả

- Không đọc được `origin/main`, hoặc `main` không có file `.avsc` nào: thoát với lỗi, không coi là "file mới".
- Luôn so với `main`, kể cả khi PR nhắm vào nhánh khác, vì `main` là bản đang chạy.

### 4.4. Nơi áp dụng

- `contracts-ci.yml`: tải thêm `origin/main`, chạy test của `check.py` rồi chạy `check.py`.
- Schema Registry trong Compose và trong `tests/e2e` đổi từ `backward` sang `full`: lớp chặn thứ hai lúc đăng ký schema.
- `check.py` không kiểm `default` sai kiểu. Avro Java từ chối schema như vậy (đã thử với `int`), và CI của Payment, Policy sinh code từ `.avsc` mỗi khi `contracts/events` đổi.

Giới hạn chấp nhận: chỉ so với bản mới nhất trên `main`. Xóa một field tùy chọn rồi vài tuần sau thêm lại cùng tên với kiểu khác thì không bị bắt.

## 5. Phần 2: chạy thử image

### 5.1. Cách chạy

`infra/docker/docker-compose.smoke.yml` chồng lên `docker-compose.yml` sẵn có, thêm bốn service build từ Dockerfile của chúng. `docker compose up --build --wait <service>` chỉ bật những gì service đó cần và trả mã lỗi nếu có container không khỏe.

| Service | Hạ tầng bật kèm | Được coi là chạy được khi |
| --- | --- | --- |
| Payment | Postgres, Redis | Flyway chạy xong, `/actuator/health` là `UP` |
| Policy | Postgres | Như trên |
| Gateway | Redis, Keycloak với realm thật | `/actuator/health` ở cổng 8084 là `UP` |
| AI | Postgres có pgvector | `alembic upgrade head` chạy từ chính image đó thành công, rồi `/health` trả 200 |

- Gateway cần Keycloak thật vì nó đọc cấu hình issuer lúc khởi động; thiếu thì thoát ngay.
- Payment chạy profile `local`. Profile mặc định cố ý không có ngân hàng giả nên không khởi động (`PaymentConfig`).
- Bản chạy thử không mở cổng ra máy và để DB trong bộ nhớ, dùng tên project riêng `insurbank-smoke`. Chạy trên máy không đụng hạ tầng `make infra-up` và không để lại volume.
- AI chạy với `VISION_PROVIDER` và `CHAT_PROVIDER` là `ollama` dù không có Ollama. Chế độ `fake` không đọc prompt, nên image thiếu `prompts/` vẫn xanh; với `ollama` thì prompt được nạp lúc khởi động, còn không gọi được Ollama chỉ là cảnh báo.
- Mỗi lần chạy đều tạo lại container. Lần hỏng để container lại cho người xem log; nếu lần sau dùng lại DB đó thì migration vừa sửa không được chạy.
- Kafka và Schema Registry không được bật: service khởi động được khi chưa có Kafka, còn luồng qua Kafka đã có `make e2e` kiểm.
- Mật khẩu lấy từ `.env.example`, chỉ là giá trị giả.

### 5.2. Sửa Dockerfile

| Service | Sửa | Vì sao |
| --- | --- | --- |
| AI | Thêm `alembic.ini` và `alembic/` | Triển khai phải chạy migration từ đúng image đang triển khai |
| AI | `uv sync --locked` | `uv.lock` lệch `pyproject.toml` thì build đỏ, thay vì âm thầm cài bản khác với bản đã test |
| Payment, Policy, Gateway | Bỏ bước `dependency:go-offline` | Bước này tải thêm nhiều file mà build không cần (VD mô tả thư viện Google Cloud), trong khi cache mount đã giữ thư viện giữa các lần build trên máy |

Bảng giá `price_reference.csv` là dữ liệu của công ty bảo hiểm, đổi giá không cần build lại image. Vì vậy nó được mount và trỏ bằng `PRICE_REFERENCE_PATH`; trên Kubernetes sẽ là ConfigMap. Thiếu file thì service vẫn cố ý không khởi động.

### 5.3. Trong CI

- `.github/workflows/image-smoke.yml` là workflow dùng chung, nhận tên service. Mỗi workflow của service gọi nó thành một job `image`, chạy song song với test, đúng ADR-0001.
- Job `image` cũng chạy khi sửa `infra/docker/`, `.env.example`, `Makefile` hoặc chính workflow dùng chung, vì mỗi thứ đó đều có thể làm service không khởi động được. Đổi lại, sửa một trong số đó thì CI của cả bốn service cùng chạy.
- Lỗi thì in trạng thái và log của các container. Trên GitHub máy chạy bị bỏ sau mỗi job nên không cần dọn; trên máy thì dùng `make image-smoke-down`.
- Mỗi job tối đa 20 phút.
- **Không dùng cache của GitHub Actions cho image Java.** Tài liệu Docker ghi rõ cache mount (nơi chứa `/root/.m2`) không được lưu vào đó, nên bật cũng vẫn tải lại thư viện. *Cập nhật 27/12:* tải lại từ đầu mỗi lần làm CI đỏ khi Maven Central trả 429, nên trước khi build, action `seed-maven-cache` chép kho Maven mà job test đã cache vào cache mount đó.
- Trên máy: `make image-smoke SERVICE=payment-service`.

## 6. Số đo khi thử

Đo ngày 25/12/2026 trên máy của Thien, dùng bản nháp ngoài repo. RAM trống còn 0,5 đến 1,5 GB nên chỉ dùng để biết cách này chạy được.

| Bước | Kết quả |
| --- | --- |
| AI: migration và khởi động | 13 giây |
| Policy khởi động | 35 giây |
| Payment khởi động | 41 giây |
| Gateway cùng Keycloak | 80 giây |
| Image AI thiếu `alembic` | Báo lỗi sau 9 giây, mã 1 |
| Build image Payment, cache trống, có `go-offline` | Dừng sau 14 phút khi chưa xong bước đó |
| Build image Payment, cache trống, bỏ `go-offline` | Bước Maven 7 phút 35 giây |

Ba dịch vụ Java khởi động bằng jar build sẵn trên máy, đóng gói theo đúng các bước của Dockerfile. Hai lần build Payment có lúc chạy chồng nhau nên chỉ nên đọc là "nhanh hơn nhiều", không phải tỉ lệ chính xác. Phần lớn thời gian là độ trễ mạng của từng file nhỏ, nên con số trên GitHub phải đo ở PR đầu tiên.

Đo lại cùng ngày bằng `make image-smoke` ở nhánh PR 2, tính cả build, khởi động và dọn. Kho thư viện Maven trong cache mount đã có một phần từ lần thử trước.

| Service | Kết quả |
| --- | --- |
| AI, Dockerfile cũ | Đỏ: `ai-migrate` báo `No 'script_location' key found in configuration` |
| AI, sau khi sửa | 68 giây |
| Policy | 259 giây, trong đó Maven tải thư viện và build 220 giây |
| Payment, chạy sau Policy | 95 giây |
| Gateway cùng Keycloak | 139 giây |
| Gateway trỏ sang realm không có | Đỏ sau 62 giây, log nêu tên realm |

Sau mỗi lần chạy không còn container, network hay volume nào của `insurbank-smoke`. Image vừa build được giữ lại để lần sau nhanh hơn, mỗi image khoảng 400 đến 520 MB.

Reviewer độc lập đọc nhánh này và tìm ra hai lỗi mà các lần chạy trên đều xanh:

- **Compose của GitHub cũ hơn máy Thien** (5.1.3 so với 5.7.1). `!reset` đặt trong anchor rồi dùng qua alias thì bản cũ làm mất, nên `payment-db` và `policy-db` giữ nguyên cổng và volume. Đã ghi `!reset` thẳng ở từng service.
- **Image AI thiếu `prompts/` vẫn xanh**, vì bản chạy thử dùng chế độ `fake`. Sau khi đổi sang `ollama`, bỏ dòng `COPY prompts` thì đỏ với `Không có prompt 'ocr_invoice'`.

Cùng lượt đó sửa healthcheck của ba Postgres thành `pg_isready -h 127.0.0.1`. Lúc khởi tạo, image Postgres chạy một server tạm chỉ nghe Unix socket, nên lệnh cũ có thể báo khỏe trước khi nhận kết nối mạng.

## 7. Kiểm chứng

- **Luật hợp đồng:** test viết trước cho từng luật, gồm hai ca ở mục 1; ca hợp lệ (thêm field có `default`) phải qua; không có `origin/main` phải lỗi. Khi làm xong, đối chiếu kết quả với Avro Java một lần và ghi vào PR.
- **Image:** chạy cả bốn service trên CI. Phá thử: bỏ `alembic` khỏi image AI thì job phải đỏ.
- **Không hỏng cái cũ:** `make e2e` với Registry mức `full`; `mvn verify` của các service Java qua CI.

## 8. Chia PR

1. **Hợp đồng:** `check.py` và test, hook, `contracts-ci.yml`, mức `full`, ADR-0019, `CLAUDE.md`, `contracts/README.md`.
2. **Image:** Dockerfile, `docker-compose.smoke.yml`, workflow dùng chung, `make image-smoke`, README.

Hai PR không phụ thuộc nhau.

## 9. Để sang bước Kubernetes

- **Đăng ký schema.** Production đặt `auto.register.schemas: false` nhưng chưa có gì đăng ký schema.
- **Thứ tự đăng ký và deploy.** Đã chốt ở ADR-0020: producer ghi bằng schema của chính nó (`use.latest.version: false` cùng `avro.remove.java.properties: true`), nên phải đăng ký `.avsc` của bản phát hành cho từng topic và `.DLT` trước khi chạy pod mới, và không xóa version cũ. Bước Kubernetes còn phải hiện thực thứ tự này.
- **`runAsNonRoot`.** Dockerfile ghi `USER app` bằng tên, trong khi Kubernetes cần số UID để kiểm. Đặt `runAsUser` trong manifest hoặc đổi sang UID số.
- **Nạp điều khoản hợp đồng** (`ingest_clauses`) từ `mock-data/policy-rules` khi chạy trong container.

## 10. Câu hỏi phỏng vấn

- **Vì sao không dùng BACKWARD như mặc định của Confluent?** Vì hai service vừa gửi vừa nhận sự kiện của nhau, không có thứ tự nâng cấp nào mà consumer luôn đi trước. Rolling deploy cần đọc được cả hai chiều.
- **Đã có Schema Registry, sao còn script riêng?** Registry chỉ so kiểu gốc của Avro. Đổi `scale` của số tiền vẫn hợp lệ với nó, và consumer cũ đọc 500.000 thành 5.000.
- **Build image xanh rồi, sao phải chạy thử?** Vì image AI của chính dự án này build xanh mà không khởi động được.
