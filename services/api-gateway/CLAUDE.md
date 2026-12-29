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

- HTML + JavaScript thuần, không build, không thư viện ngoài. Mọi dữ liệu từ server đi qua `textContent` (không `innerHTML`).
- `api()` thêm `X-XSRF-TOKEN` cho request khác GET; 401 thì chuyển về `/`. Mỗi lần bấm nộp/duyệt sinh `Idempotency-Key` mới bằng `crypto.randomUUID()`; gửi lại do lỗi mạng thì giữ khóa cũ.
- Nộp đồng thời 2 hồ sơ: hai ảnh thì mỗi hồ sơ một ảnh (demo hạn mức E2), một ảnh thì dùng chung (demo trùng hóa đơn). Nộp một hồ sơ chỉ nhận một ảnh.
- Poll `GET /api/policy/v1/claims/{id}` mỗi 2 s, chỉ dừng ở trạng thái cuối hoặc 404 (lỗi 5xx tạm thời thì poll tiếp).
- Nút Duyệt chỉ là giao diện: Policy kiểm lại scope, người duyệt khác người nộp (403 `CLAIM_SELF_REVIEW`, ADR-0022), trạng thái, trần số tiền và trùng hóa đơn. Nút khóa khi SIU hoặc khi `invoice.duplicateOfClaimId` có giá trị (`state.approveLocked`).
- Kiểm cú pháp: `node --check src/main/resources/static/app.js` (nếu có Node).

## Test

- `KeycloakRealmTest` (unit): đọc `infra/keycloak/insurbank-realm.json`. Sửa realm thì chạy test này; CI Gateway chạy cả khi đổi `infra/keycloak/**`.
- `GatewayBffIT` (`mvn verify`, cần Docker cho Redis): `support/FakeKeycloak` (JDK `HttpServer`: discovery, JWKS, `/auth`, `/token` kiểm PKCE S256 và Basic auth, `/userinfo`, `/logout`), `support/DownstreamStub` ghi lại request xuống service, `support/Browser` (cookie, không tự theo redirect).
- Netty ghi cờ cookie là `HTTPOnly`: so sánh không phân biệt hoa thường.

## Keycloak (`infra/keycloak/insurbank-realm.json`)

- Secret và mật khẩu chỉ là placeholder `${...}`, Keycloak thay bằng biến môi trường lúc import. Không ghi giá trị thật vào file.
- Scope chỉ cấp qua vai trò (`scopeMappings`), client `fullScopeAllowed = false`.
- File liệt kê `clientScopes` nên phải tự khai báo `basic` (mapper `sub`) và `profile`; thiếu `basic` thì token không có `sub`.
- Mọi người dùng, kể cả người dùng dịch vụ của `policy-service` (`serviceAccountClientId`), có `id` cố định vì `id` là `sub` của token. Container không có volume: thiếu `id` thì mỗi lần tạo lại là một `sub` mới, AI coi Policy là chủ khác và job OCR cũ mất liên kết. Không đổi các `id` này; thêm client có `serviceAccountsEnabled` thì khai báo luôn người dùng dịch vụ (`KeycloakRealmTest` kiểm).
- Realm chỉ được import ở lần khởi động đầu của container. Sửa realm thì tạo lại container Keycloak (dev mode không có volume dữ liệu).
- Thu tay kỳ phí ở Payment (`/v1/payments`, ADR-0013) cần scope `payments:collect`, chỉ cấp qua vai trò `payments-collector` (Thien chốt 21/12). Client `insurbank-web` có scope này trong `defaultClientScopes`, nhưng không người dùng demo nào có vai trò: `officer`/`reviewer` đăng nhập Gateway vẫn bị Payment trả 403. Muốn demo thu tay thì gán vai trò trong admin console Keycloak.
