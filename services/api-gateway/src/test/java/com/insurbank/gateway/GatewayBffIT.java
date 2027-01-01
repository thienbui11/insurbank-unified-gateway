package com.insurbank.gateway;

import static com.insurbank.gateway.support.Browser.location;
import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.gateway.support.Browser;
import com.insurbank.gateway.support.DownstreamStub;
import com.insurbank.gateway.support.DownstreamStub.Received;
import com.insurbank.gateway.support.FakeKeycloak;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.TestSocketUtils;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/**
 * Gateway thật (Netty, cổng ngẫu nhiên) với Redis thật, Keycloak giả và Policy/Payment giả. Đi đủ luồng trình duyệt:
 * đăng nhập Authorization Code + PKCE, cookie phiên, CSRF, TokenRelay xuống service; và luồng Bearer của client ngoài.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability(tracing = false) // mặc định @SpringBootTest tắt exporter: /actuator/prometheus luôn 404
@Testcontainers
class GatewayBffIT {

    private static final int BURST = 3;

    @Container
    @ServiceConnection(name = "redis")
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:7-alpine")).withExposedPorts(6379);

    /**
     * Cổng cố định như production, không phải 0: Spring Cloud Gateway bỏ qua request tới cổng quản trị bằng cách so cổng
     * của request với giá trị cấu hình.
     */
    static final int MANAGEMENT_PORT = TestSocketUtils.findAvailableTcpPort();

    static final FakeKeycloak KEYCLOAK = FakeKeycloak.start();
    static final DownstreamStub POLICY = DownstreamStub.start();
    static final DownstreamStub PAYMENT = DownstreamStub.start();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("management.server.port", () -> MANAGEMENT_PORT);
        registry.add("JWT_ISSUER_URI", KEYCLOAK::issuer);
        registry.add("GATEWAY_CLIENT_SECRET", () -> FakeKeycloak.CLIENT_SECRET);
        registry.add("POLICY_SERVICE_URL", POLICY::baseUrl);
        registry.add("PAYMENT_SERVICE_URL", PAYMENT::baseUrl);
        registry.add("CLAIM_COMMANDS_BURST_CAPACITY", () -> String.valueOf(BURST));
        registry.add("CLAIM_COMMANDS_REPLENISH_RATE", () -> "1");
    }

    @LocalServerPort
    int port;

    @LocalManagementPort
    int managementPort;

    @BeforeEach
    void resetStubs() {
        POLICY.reset();
        PAYMENT.reset();
    }

    @AfterAll
    static void stopStubs() {
        KEYCLOAK.close();
        POLICY.close();
        PAYMENT.close();
    }

    // ---------- Trình duyệt chưa đăng nhập ----------

    @Test
    @DisplayName("Trang chưa đăng nhập chuyển sang Keycloak, API trả 401 và không chạm service")
    void shouldRedirectPageButRejectApiWhenNotLoggedIn() {
        Browser browser = new Browser(gateway());

        HttpResponse<String> page = browser.get("/");
        HttpResponse<String> api = browser.send(HttpRequest.newBuilder(browser.resolve("/api/policy/v1/claims/CLM-2026-0000000000AB"))
                .header("Accept", "application/json"));

        assertThat(page.statusCode()).isEqualTo(302);
        assertThat(location(page)).endsWith("/oauth2/authorization/keycloak");
        assertThat(api.statusCode()).isEqualTo(401);
        assertThat(POLICY.received()).isEmpty();
    }

    // ---------- Cổng quản trị ----------

    @Test
    @DisplayName("Số liệu chỉ có ở cổng quản trị: cổng công khai không trả số liệu cho người chưa đăng nhập")
    void shouldServeMetricsOnlyOnManagementPort() {
        Browser internet = new Browser(gateway());
        Browser prometheus = new Browser(management());

        assertThat(List.of("/actuator/prometheus", "/actuator/health", "/actuator/info"))
                .allSatisfy(path -> assertThat(internet.send(scrape(path, internet)).statusCode()).as(path).isEqualTo(404));
        HttpResponse<String> metrics = prometheus.send(scrape("/actuator/prometheus", prometheus));
        assertThat(metrics.statusCode()).isEqualTo(200);
        assertThat(metrics.body()).contains("jvm_memory_used_bytes");
    }

    @Test
    @DisplayName("Health mở cho Kubernetes ở cổng quản trị, không cần đăng nhập")
    void shouldExposeHealthWithoutLogin() {
        Browser kubelet = new Browser(management());

        HttpResponse<String> health = kubelet.send(json("/actuator/health", kubelet));

        assertThat(health.statusCode()).isEqualTo(200);
    }

    @Test
    @DisplayName("Endpoint actuator khác vẫn đóng ở cổng quản trị")
    void shouldKeepOtherActuatorEndpointsClosed() {
        Browser prometheus = new Browser(management());

        assertThat(List.of("/actuator/env", "/actuator/gateway/routes", "/actuator/heapdump"))
                .allSatisfy(path -> assertThat(prometheus.send(scrape(path, prometheus)).statusCode())
                        .as(path)
                        .isNotEqualTo(200));
    }

    @Test
    @DisplayName("Token hợp lệ cũng không đi vòng được qua cổng quản trị để tới service")
    void shouldNotRouteApiThroughManagementPort() {
        String token = KEYCLOAK.serviceToken("claims-batch", "claims:submit");
        Browser client = new Browser(gateway());
        Browser detour = new Browser(management());

        HttpResponse<String> routed = client.send(bearerSubmit(client, token));
        HttpResponse<String> blocked = detour.send(bearerSubmit(detour, token));

        assertThat(routed.statusCode()).isEqualTo(202);
        assertThat(blocked.statusCode()).isEqualTo(404);
        assertThat(POLICY.received()).hasSize(1);
    }

    // ---------- Đăng nhập (BFF) ----------

    @Test
    @DisplayName("Đăng nhập dùng PKCE, đổi session id, cookie phiên HttpOnly + SameSite=Lax, trang có CSP")
    void shouldLoginWithPkceAndIssueHardenedSessionCookie() {
        Login login = login("officer-login", "claims:submit");

        assertThat(KEYCLOAK.tokenRequests()).anySatisfy(form -> {
            assertThat(form).containsEntry("grant_type", "authorization_code");
            assertThat(form.get("code_verifier")).isNotBlank();
        });
        assertThat(login.sessionAfter()).isNotEqualTo(login.sessionBefore()); // chống session fixation
        assertThat(login.setCookies()).anySatisfy(cookie -> assertThat(cookie)
                .startsWith("SESSION=")
                .containsIgnoringCase("HttpOnly") // Netty viết "HTTPOnly"; tên thuộc tính cookie không phân biệt hoa thường
                .containsIgnoringCase("SameSite=Lax"));
        assertThat(login.home().statusCode()).isEqualTo(200);
        assertThat(login.home().body()).contains("InsurBank");
        assertThat(login.home().headers().firstValue("Content-Security-Policy")).hasValueSatisfying(csp -> assertThat(csp)
                .contains("script-src 'self'")
                .contains("form-action 'self' " + URI.create(KEYCLOAK.issuer()).resolve("/").toString().replaceAll("/$", "")));
        // JavaScript phải đọc được cookie CSRF để gửi lại trong header X-XSRF-TOKEN
        assertThat(login.browser().httpCookie("XSRF-TOKEN"))
                .hasValueSatisfying(cookie -> assertThat(cookie.isHttpOnly()).isFalse());
    }

    @Test
    @DisplayName("/api/me trả tên, mã người dùng và scope của phiên, không trả token")
    void shouldDescribeSessionWithoutExposingTokens() {
        Browser reviewer = login("reviewer-me", "claims:submit", "claims:approve").browser();

        HttpResponse<String> me = reviewer.send(json("/api/me", reviewer));

        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(me.body())
                .contains("\"username\":\"reviewer-me\"")
                .contains("\"subject\":\"sub-reviewer-me\"")
                .contains("claims:approve")
                .contains("claims:submit")
                .doesNotContain(KEYCLOAK.accessTokenOf("reviewer-me"));
    }

    @Test
    @DisplayName("Module, CSS và phông của trang: đúng loại nội dung, có CSP, nguyên từng byte; chưa đăng nhập thì không lấy được")
    void shouldServePageModulesAndFontsWithCsp() throws IOException {
        Map<String, String> files = Map.of(
                "/app.js", "text/javascript",
                "/api.js", "text/javascript",
                "/claim-view.js", "text/javascript",
                "/queue-view.js", "text/javascript",
                "/ribbon.js", "text/javascript",
                "/app.css", "text/css",
                "/fonts/alegreya-sans-400-vietnamese.woff2", "font/woff2");
        Browser officer = login("officer-page", "claims:submit").browser();

        for (Map.Entry<String, String> file : files.entrySet()) {
            HttpResponse<byte[]> response = officer.getBytes(file.getKey());

            assertThat(response.statusCode()).as(file.getKey()).isEqualTo(200);
            // Trình duyệt từ chối chạy ES module nếu Content-Type không phải JavaScript
            assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith(file.getValue());
            assertThat(response.headers().firstValue("Content-Security-Policy").orElseThrow()).contains("script-src 'self'");
            assertThat(response.body()).as(file.getKey())
                    .isEqualTo(Files.readAllBytes(Path.of("src/main/resources/static" + file.getKey())));
        }
        assertThat(new Browser(gateway()).getBytes("/app.js").statusCode()).isEqualTo(302);
    }

    @Test
    @DisplayName("Lệnh đổi trạng thái qua phiên trình duyệt thiếu CSRF token thì 403, không tới Policy")
    void shouldRejectSessionPostWithoutCsrfToken() {
        Browser officer = login("officer-csrf", "claims:submit").browser();

        HttpResponse<String> response = officer.send(multipartSubmit(officer, null));

        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(POLICY.received()).isEmpty();
    }

    @Test
    @DisplayName("Nộp hồ sơ qua phiên: Gateway gắn token của người dùng, bỏ cookie, bỏ tiền tố, giữ nguyên multipart")
    void shouldRelayUserTokenAndStripBrowserCredentials() {
        Browser officer = login("officer-relay", "claims:submit").browser();
        String csrf = officer.cookie("XSRF-TOKEN").orElseThrow();

        HttpResponse<String> response = officer.send(multipartSubmit(officer, csrf));

        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(response.body()).contains("CLM-2026-0000000000AB");
        Received received = POLICY.received().getFirst();
        assertThat(received.method()).isEqualTo("POST");
        assertThat(received.pathAndQuery()).isEqualTo("/v1/claims");
        assertThat(received.headers())
                .containsEntry("Authorization", "Bearer " + KEYCLOAK.accessTokenOf("officer-relay"))
                .containsKey("Idempotency-Key")
                .doesNotContainKey("Cookie")
                .doesNotContainKey("X-XSRF-TOKEN");
        assertThat(new String(received.body(), StandardCharsets.UTF_8)).contains(MULTIPART_MARKER);
    }

    @Test
    @DisplayName("GET qua phiên tới Payment: TokenRelay, không cần CSRF")
    void shouldRelayTokenOnSafeRequestsToPayment() {
        Browser reviewer = login("reviewer-payout", "claims:approve").browser();

        HttpResponse<String> response = reviewer.send(json("/api/payment/v1/disbursements?claimId=CLM-2026-0000000000AB", reviewer));

        assertThat(response.statusCode()).isEqualTo(200);
        Received received = PAYMENT.received().getFirst();
        assertThat(received.pathAndQuery()).isEqualTo("/v1/disbursements?claimId=CLM-2026-0000000000AB");
        assertThat(received.headers()).containsEntry("Authorization", "Bearer " + KEYCLOAK.accessTokenOf("reviewer-payout"));
    }

    @Test
    @DisplayName("Đăng xuất: cần CSRF, chuyển sang end-session của Keycloak, phiên Gateway hết hiệu lực")
    void shouldLogoutLocallyAndAtKeycloak() {
        Browser officer = login("officer-logout", "claims:submit").browser();
        String csrf = officer.cookie("XSRF-TOKEN").orElseThrow();

        HttpResponse<String> logout = officer.send(HttpRequest.newBuilder(officer.resolve("/logout"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(BodyPublishers.ofString("_csrf=" + csrf)));
        HttpResponse<String> me = officer.send(json("/api/me", officer));

        assertThat(logout.statusCode()).isEqualTo(302);
        assertThat(location(logout))
                .startsWith(KEYCLOAK.issuer() + "/protocol/openid-connect/logout")
                .contains("id_token_hint=")
                .contains("post_logout_redirect_uri=");
        assertThat(me.statusCode()).isEqualTo(401);
    }

    // ---------- Bearer (client ngoài) ----------

    @Test
    @DisplayName("Bearer hợp lệ: chuyển nguyên token xuống service, không cần CSRF (không có cookie)")
    void shouldPassBearerTokenThroughUnchanged() {
        String token = KEYCLOAK.serviceToken("claims-batch", "claims:submit");
        Browser client = new Browser(gateway());

        HttpResponse<String> response = client.send(bearerSubmit(client, token));

        assertThat(response.statusCode()).isEqualTo(202);
        assertThat(POLICY.received().getFirst().headers()).containsEntry("Authorization", "Bearer " + token);
    }

    @Test
    @DisplayName("Upgrade: websocket được chuyển như HTTP thường: hệ thống không có WebSocket (ADR-0024)")
    void shouldTreatWebSocketUpgradeAsPlainHttp() throws IOException {
        String token = KEYCLOAK.serviceToken("claims-batch", "claims:approve");
        String request = "GET /api/payment/v1/disbursements?claimId=CLM-2026-0000000000AB HTTP/1.1\r\n"
                + "Host: localhost\r\nAuthorization: Bearer " + token + "\r\nUpgrade: websocket\r\nConnection: close\r\n\r\n";

        // HttpClient của JDK không cho đặt header Upgrade
        String response;
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }

        assertThat(response).startsWith("HTTP/1.1 200").doesNotContain(token);
        assertThat(PAYMENT.received()).singleElement()
                .satisfies(received -> assertThat(received.headers()).containsEntry("Authorization", "Bearer " + token));
    }

    @Test
    @DisplayName("Bearer hết hạn hoặc ký bằng khóa lạ thì 401, không tới service")
    void shouldRejectExpiredOrForgedBearerToken() {
        Browser client = new Browser(gateway());

        HttpResponse<String> expired = client.send(bearerSubmit(client, KEYCLOAK.expiredServiceToken("claims-batch")));
        HttpResponse<String> forged = client.send(bearerSubmit(client, KEYCLOAK.forgedServiceToken("claims-batch", "claims:submit")));

        assertThat(expired.statusCode()).isEqualTo(401);
        assertThat(forged.statusCode()).isEqualTo(401);
        assertThat(POLICY.received()).isEmpty();
    }

    @Test
    @DisplayName("Ảnh quá 6 MB bị chặn ở Gateway (413), không chiếm băng thông Policy")
    void shouldRejectOversizedUploadAtGateway() {
        Browser client = new Browser(gateway());
        String token = KEYCLOAK.serviceToken("claims-size", "claims:submit");

        HttpResponse<String> response = client.send(HttpRequest.newBuilder(client.resolve("/api/policy/v1/claims"))
                .expectContinue(true) // Gateway từ chối theo Content-Length trước khi nhận thân
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "multipart/form-data; boundary=x")
                .POST(BodyPublishers.ofByteArray(new byte[7 * 1024 * 1024])));

        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(POLICY.received()).isEmpty();
    }

    @Test
    @DisplayName("Rate limit theo người dùng: quá burst thì 429 và không tới Policy; người khác không bị ảnh hưởng")
    void shouldRateLimitClaimCommandsPerUser() {
        Browser client = new Browser(gateway());
        String noisy = KEYCLOAK.serviceToken("noisy-client", "claims:submit");
        String quiet = KEYCLOAK.serviceToken("quiet-client", "claims:submit");

        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < BURST + 3; i++) {
            statuses.add(client.send(bearerSubmit(client, noisy)).statusCode());
        }
        int quietStatus = client.send(bearerSubmit(client, quiet)).statusCode();

        assertThat(statuses.subList(0, BURST)).containsOnly(202);
        assertThat(statuses).contains(429);
        long accepted = statuses.stream().filter(status -> status == 202).count();
        assertThat(POLICY.received()).hasSize((int) accepted + 1);
        assertThat(quietStatus).isEqualTo(202);
    }

    @Test
    @DisplayName("Không có route tới AI Service qua Gateway")
    void shouldNotExposeAiService() {
        Browser client = new Browser(gateway());
        String token = KEYCLOAK.serviceToken("curious-client", "claims:submit");

        HttpResponse<String> response = client.send(HttpRequest.newBuilder(client.resolve("/api/ai/v1/ocr/jobs/x"))
                .header("Authorization", "Bearer " + token)
                .GET());

        assertThat(response.statusCode()).isEqualTo(404);
    }

    @Test
    @DisplayName("Đã đăng nhập cũng không đọc được actuator của service qua Gateway, kể cả khi viết lách đường dẫn")
    void shouldNotRouteServiceActuatorToLoggedInUsers() {
        Browser client = new Browser(gateway());
        String token = KEYCLOAK.serviceToken("curious-client", "claims:submit");

        List<String> leaks = new ArrayList<>();
        for (String path : List.of(
                "/api/payment/actuator/prometheus",
                "/api/policy/actuator/prometheus",
                "/api/payment//actuator/prometheus",
                "/api/payment/%61ctuator/prometheus",
                "/api/payment/v1/../actuator/prometheus",
                "/api/payment/v1/%2e%2e/actuator/prometheus")) {
            // Ghép chuỗi thay vì Browser.resolve: URI.resolve tự rút gọn ".." nên Gateway không bao giờ thấy đường dẫn gốc
            URI raw = URI.create("http://localhost:" + port + path);

            HttpResponse<String> response = client.send(HttpRequest.newBuilder(raw)
                    .header("Authorization", "Bearer " + token)
                    .GET());

            if (response.statusCode() != 400 && response.statusCode() != 404) {
                leaks.add(response.statusCode() + " " + path);
            }
        }
        assertThat(leaks).isEmpty();
        assertThat(PAYMENT.received()).isEmpty();
        assertThat(POLICY.received()).isEmpty();
    }

    // ---------- Hỗ trợ ----------

    private static final String MULTIPART_MARKER = "policyId-" + UUID.randomUUID();

    private URI gateway() {
        return URI.create("http://localhost:" + port + "/");
    }

    private URI management() {
        return URI.create("http://localhost:" + managementPort + "/");
    }

    private record Login(Browser browser, String sessionBefore, String sessionAfter, List<String> setCookies,
            HttpResponse<String> home) {}

    /** Đi đúng các bước trình duyệt thật đi: Gateway → Keycloak (đăng nhập ngay) → callback Gateway → trang chủ. */
    private Login login(String username, String... scopes) {
        KEYCLOAK.nextLogin(username, scopes);
        Browser browser = new Browser(gateway());

        HttpResponse<String> page = browser.get("/");
        assertThat(page.statusCode()).isEqualTo(302);
        HttpResponse<String> toKeycloak = browser.get(location(page));
        assertThat(toKeycloak.statusCode()).isEqualTo(302);
        assertThat(location(toKeycloak))
                .startsWith(KEYCLOAK.issuer() + "/protocol/openid-connect/auth")
                .contains("code_challenge_method=S256");
        String sessionBefore = browser.cookie("SESSION").orElseThrow();
        HttpResponse<String> callback = browser.get(location(toKeycloak));
        assertThat(callback.statusCode()).isEqualTo(302);
        HttpResponse<String> afterLogin = browser.get(location(callback));
        assertThat(afterLogin.statusCode()).as("callback đổi mã lấy token").isEqualTo(302);
        String sessionAfter = browser.cookie("SESSION").orElseThrow();
        HttpResponse<String> home = browser.get(location(afterLogin));
        return new Login(browser, sessionBefore, sessionAfter, afterLogin.headers().allValues("Set-Cookie"), home);
    }

    private static HttpRequest.Builder json(String path, Browser browser) {
        return HttpRequest.newBuilder(browser.resolve(path)).header("Accept", "application/json").GET();
    }

    /** Nhận mọi kiểu nội dung như Prometheus: {@code Browser.get} chỉ nhận HTML, endpoint số liệu sẽ trả 406. */
    private static HttpRequest.Builder scrape(String path, Browser client) {
        return HttpRequest.newBuilder(client.resolve(path)).header("Accept", "*/*").GET();
    }

    private static HttpRequest.Builder multipartSubmit(Browser browser, String csrf) {
        String boundary = "it-" + UUID.randomUUID();
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"policyId\"\r\n\r\n" + MULTIPART_MARKER + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"image\"; filename=\"invoice.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n" + "PNGDATA" + "\r\n"
                + "--" + boundary + "--\r\n";
        HttpRequest.Builder request = HttpRequest.newBuilder(browser.resolve("/api/policy/v1/claims"))
                .header("Accept", "application/json")
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Idempotency-Key", "it-" + UUID.randomUUID())
                .POST(BodyPublishers.ofString(body));
        if (csrf != null) {
            request.header("X-XSRF-TOKEN", csrf);
        }
        return request;
    }

    private static HttpRequest.Builder bearerSubmit(Browser browser, String token) {
        return multipartSubmit(browser, null).header("Authorization", "Bearer " + token);
    }
}
