# API Gateway: ghi chú cho Claude

Đọc kèm `CLAUDE.md` gốc. Thiết kế: [`docs/plans/2026-12-21-claim-submission-week10-design.md`](../../docs/plans/2026-12-21-claim-submission-week10-design.md) mục 3.3, 3.4, 7 và 12 (điểm lệch khi hiện thực 10b).

## Vai trò

Gateway là **BFF** cho trang web và cổng vào cho client có Bearer token. Không chứa nghiệp vụ, không quyết định tiền, không có DB. Mọi kiểm quyền nghiệp vụ (scope `claims:submit`, `claims:approve`, Fraud Score) vẫn nằm ở Policy; Gateway chỉ xác thực, chuyển token và chặn lạm dụng.

## Hai chuỗi bảo mật (`security/SecurityConfig`)

1. `@Order(1)` **Bearer**: chỉ khớp `/api/**` **có** header `Authorization: Bearer`. Resource server JWT (cùng issuer), không phiên, không CSRF, không lưu request. Thiếu điều kiện "có Bearer" thì trình duyệt cũng rơi vào chuỗi này và mất CSRF.
2. `@Order(2)` **trình duyệt**: `oauth2Login` + PKCE (`OAuth2AuthorizationRequestCustomizers.withPkce()`), CSRF bằng cookie (`CookieServerCsrfTokenRepository.withHttpOnlyFalse()` + `ServerCsrfTokenRequestAttributeHandler` dạng thường, không XOR, vì JavaScript gửi lại nguyên giá trị cookie), `CsrfCookieWebFilter` để token hoãn được ghi ra cookie ngay. `/api/**` chưa đăng nhập trả 401 (JavaScript tự chuyển hướng), trang thì chuyển hướng sang Keycloak.

- Authorized client lưu trong `WebSession` (`WebSessionServerOAuth2AuthorizedClientRepository`): token chết theo phiên. Phiên ở bộ nhớ nên **một instance**; nhiều instance cần Spring Session Redis.
- Đăng xuất: `OidcClientInitiatedServerLogoutSuccessHandler` gọi `end_session` của Keycloak, quay về `{baseUrl}/`.
- CSP dựng ở `SecurityConfig.contentSecurityPolicy(issuerUri)`: `form-action` phải có origin của Keycloak để form đăng xuất/đăng nhập chạy được. Trang tĩnh **không được** có script hay style inline.

## Cổng quản trị 8084

- Actuator (`health`, `info`, `prometheus`) chỉ có ở `management.server.port` 8084, không cần token. Cổng công khai 8080 trả 404 cho các đường dẫn này. Prometheus và probe Kubernetes gọi 8084; không mở 8084 ra ngoài.
- `SecurityConfig` áp dụng cho cả hai cổng, nên endpoint actuator khác vẫn đòi đăng nhập ở 8084. Spring Cloud Gateway không khớp route nào trên cổng quản trị, kể cả với Bearer token hợp lệ (`GatewayBffIT` kiểm).
- Route chỉ nhận `/api/<service>/v1/**`. Đừng nới lại thành `/api/<service>/**`: Gateway bỏ tiền tố rồi chuyển tiếp, nên `/api/payment/actuator/prometheus` từng cho mọi người đã đăng nhập đọc số liệu nội bộ (`GatewayBffIT.shouldNotRouteServiceActuatorToLoggedInUsers`).
- Trên Kubernetes, NetworkPolicy không mở 8084 cho pod nào; probe của kubelet vẫn tới được vì đi từ node (ADR-0021, `infra/k8s/check.py` kiểm).
- `GatewayBffIT` cần `@AutoConfigureObservability`: thiếu nó thì exporter bị tắt trong test và `/actuator/prometheus` luôn 404.

## Route (`application.yml`)

- `claim-commands` (POST nộp hồ sơ và review) đứng trước `policy-service`: `RequestSize` 6 MB, `RequestRateLimiter`, `TokenRelay`, `StripPrefix=2`.
- `default-filters` bỏ `Cookie` và `X-XSRF-TOKEN` trước khi chuyển xuống service. Service chỉ tin Bearer token.
- **Không** mở route tới AI Service: chỉ Policy gọi AI bằng token client-credentials của chính nó.
- Thêm route mới: nghĩ trước nó cần rate limit không, và có cần giới hạn method (`Method=`) không.

## Rate limit (`ratelimit/RateLimitConfig`)

- Khóa = `routeId:principal.getName()` (= `sub`). `RequestRateLimiter` chỉ dùng giá trị `KeyResolver` làm khóa, nên phải tự ghép `routeId`. Khai báo một bean `KeyResolver` bất kỳ là tắt `PrincipalNameKeyResolver` mặc định.
- Redis sập thì rate limiter **mở** (cho qua): chấp nhận được vì đây chỉ là chống lạm dụng, khác khóa Redis của Payment (đóng khi sập, ADR-0006).

## Trang web (`src/main/resources/static/`)

Thiết kế: [`docs/plans/2026-12-29-claim-page-design.md`](../../docs/plans/2026-12-29-claim-page-design.md) (mục 14 là điều chỉnh sau PR 64, 65; mục 15 sau rà soát độc lập), hàng chờ duyệt: [`docs/plans/2026-12-31-claim-review-queue-design.md`](../../docs/plans/2026-12-31-claim-review-queue-design.md).

- HTML, CSS, ES module cùng nguồn. Không build, không `package.json`, không thư viện hay CDN, không script/style inline. Mọi dữ liệu từ server đi qua `textContent`. `static-files.test.mjs` kiểm các luật này.
- **Câu chữ và luật hiển thị nằm ở `claim-view.js`** (hàm thuần, có test), `app.js` chỉ dựng DOM và hỏi API. Thêm trạng thái, mã tín hiệu, mã từ chối thì thêm vào bảng tên ở đó cùng test; mã lạ hiện nguyên mã, trang không hỏng.
- **Hàng chờ (`#duyet`)**: câu chữ ở `queue-view.js`, lý do lấy lại từ `claim-view.js` để dòng và trang hồ sơ không nói khác nhau. `app.js` không tính thời gian chờ là nội dung: ô `time` và `#lead` sửa tại chỗ, còn dựng lại danh sách mỗi phút là mất vị trí của người dùng bàn phím và trình đọc màn hình đọc lại tiêu đề. Dựng lại thật thì trả tiêu điểm về cùng mã hồ sơ, mã đó đã rời danh sách thì về `#headline`.
- Hàng chờ hỏi mỗi 10 s và nghỉ khi thẻ bị ẩn (`visibilitychange` đánh thức qua `nudge`). `#next` (hồ sơ kế tiếp) nằm ngoài `#decision-body`, vì cột quyết định còn vẽ lại khi tiền tới nơi. Trang không tự chuyển sang hồ sơ kế tiếp. Lời mời hiện khi nút quyết định vừa biến mất vì hồ sơ đã có kết quả, dù người này bấm hay người khác bấm trước (`reviewedBy` khác `subject`).
- **Nút Duyệt và Từ chối khóa trong một giây đầu** (`HOLD_MS`): bấm đúp một dòng của hàng chờ thì cú thứ hai rơi đúng nút vừa hiện ra, và quyết định không rút lại được. Mọi chỗ bật tắt hai nút đi qua `gate()`; bật riêng một nút là mở lại đường gửi hai lệnh. Phép kiểm mới bấm bàn phím hay đọc `disabled` thì chờ nút mở khóa trước.
- Tiền là `BigInt` theo 1/100 đồng (`cents`, `vnd`), không `Number`.
- `app.js`: mỗi phần chỉ vẽ lại khi dữ liệu của nó đổi (`part`), để lượt hỏi API không xóa chữ đang gõ. Mỗi lần đổi màn hình tăng `turn`; mọi `await` phải kiểm `current()` rồi mới ghi vào trang, không thì số tiền của hồ sơ này hiện dưới tên hồ sơ kia.
- Hỏi hồ sơ mỗi 2 s tới trạng thái cuối, hỏi OCR mỗi 10 s tới khi có kết quả; 404 thì dừng, lỗi tạm thời thì hỏi tiếp.
- `Idempotency-Key` (`requestKeys` trong `api.js`): cùng nội dung thì cùng khóa, tới khi trang đọc trọn câu trả lời thành công rồi mới gọi `settle`. Nộp cặp thì `settle` khi **cả hai** đã được nhận. Đừng bỏ khóa theo mã lỗi: 429 hay 403 có thể đến sau một lần gửi đã được ghi mà trang không hay.
- Lời gọi GET có hạn chờ (`api.get`, Gateway không đặt hạn); POST thì không, vì bỏ cuộc giữa chừng là không biết máy chủ đã ghi chưa.
- Nút Duyệt chỉ là giao diện: Policy kiểm lại scope, người duyệt khác người nộp (403 `CLAIM_SELF_REVIEW`, ADR-0022), trạng thái, trần số tiền và trùng hóa đơn. Trang giấu nút với người nộp nhờ `subject` của `/api/me`, và chỉ cho từ chối khi SIU, trùng hóa đơn hoặc thiếu căn cứ (`review.blocker`).
- Nộp đồng thời 2 hồ sơ: hai ảnh thì mỗi hồ sơ một ảnh (demo hạn mức E2), một ảnh thì dùng chung (demo trùng hóa đơn). Nộp một hồ sơ chỉ nhận một ảnh.
- `ribbon.js`: khi chờ chỉ vẽ lại vài chấm sáng vì AI chạy bằng CPU của cùng máy (`make web-check` đo dưới 10% một nhân). Đừng đổi thành vẽ lại cả dải mỗi khung hình.
- Phông trong `fonts/` phải kèm giấy phép OFL; `.gitattributes` đánh dấu `*.woff2` là nhị phân.

## Test

- `KeycloakRealmTest` (unit): đọc `infra/keycloak/insurbank-realm.json`. Sửa realm thì chạy test này; CI Gateway chạy cả khi đổi `infra/keycloak/**`.
- `GatewayBffIT` (`mvn verify`, cần Docker cho Redis): `support/FakeKeycloak` (JDK `HttpServer`: discovery, JWKS, `/auth`, `/token` kiểm PKCE S256 và Basic auth, `/userinfo`, `/logout`), `support/DownstreamStub` ghi lại request xuống service, `support/Browser` (cookie, không tự theo redirect).
- `make web-test` (Node, CI chạy): hồ sơ mẫu ở `src/test/web/fixtures/` là phản hồi API thật của lượt demo 28/12/2026. Đổi hợp đồng của `GET /v1/claims/{id}`, `/ocr` hay `/v1/disbursements` thì sửa mẫu và `claim-view.js` cùng PR; đổi `GET /v1/claims?status=` thì sửa `queueItem()` trong `fixtures.mjs` và `queue-view.js`.
- `make web-check` (Playwright, chỉ chạy ở máy): sửa giao diện thì chạy và xem ảnh ở `target/web-shots/`. `preview.mjs` đọc CSP thẳng từ `SecurityConfig.contentSecurityPolicy`; đổi cách viết hàm đó thì `preview.test.mjs` báo.
- Netty ghi cờ cookie là `HTTPOnly`: so sánh không phân biệt hoa thường.

## Keycloak (`infra/keycloak/insurbank-realm.json`)

- Secret và mật khẩu chỉ là placeholder `${...}`, Keycloak thay bằng biến môi trường lúc import. Không ghi giá trị thật vào file.
- Scope chỉ cấp qua vai trò (`scopeMappings`), client `fullScopeAllowed = false`.
- File liệt kê `clientScopes` nên phải tự khai báo `basic` (mapper `sub`) và `profile`; thiếu `basic` thì token không có `sub`.
- Mọi người dùng, kể cả người dùng dịch vụ của `policy-service` (`serviceAccountClientId`), có `id` cố định vì `id` là `sub` của token. Container không có volume: thiếu `id` thì mỗi lần tạo lại là một `sub` mới, AI coi Policy là chủ khác và job OCR cũ mất liên kết. Không đổi các `id` này; thêm client có `serviceAccountsEnabled` thì khai báo luôn người dùng dịch vụ (`KeycloakRealmTest` kiểm).
- Realm chỉ được import ở lần khởi động đầu của container. Sửa realm thì tạo lại container Keycloak (dev mode không có volume dữ liệu).
- Thu tay kỳ phí ở Payment (`/v1/payments`, ADR-0013) cần scope `payments:collect`, chỉ cấp qua vai trò `payments-collector` (Thien chốt 21/12). Client `insurbank-web` có scope này trong `defaultClientScopes`, nhưng không người dùng demo nào có vai trò: `officer`/`reviewer` đăng nhập Gateway vẫn bị Payment trả 403. Muốn demo thu tay thì gán vai trò trong admin console Keycloak.
