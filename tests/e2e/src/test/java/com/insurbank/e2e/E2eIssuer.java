package com.insurbank.e2e;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Nhà phát hành token OAuth2 tối giản cho e2e, thay cho Keycloak: phục vụ OIDC discovery, JWKS và endpoint token
 * (client credentials), ký access token RS256 bằng khóa RSA sinh lúc chạy.
 *
 * <p>Service không biết mình đang chạy test: chúng chỉ nhận {@code issuer-uri} và {@code token-uri} qua tham số dòng
 * lệnh, tự tải discovery và JWKS rồi kiểm chữ ký, {@code iss}, {@code exp} như với Keycloak thật. Không thêm thư viện
 * JWT cho test: JWS RS256 chỉ là {@code base64url(header).base64url(payload)} ký {@code SHA256withRSA}.
 */
final class E2eIssuer implements AutoCloseable {

    private static final String REALM_PATH = "/realms/e2e";
    private static final String JWKS_PATH = REALM_PATH + "/protocol/openid-connect/certs";
    private static final String TOKEN_PATH = REALM_PATH + "/protocol/openid-connect/token";
    private static final String KEY_ID = "e2e-rs256";
    private static final Duration TOKEN_LIFETIME = Duration.ofHours(1);
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    /** Client dịch vụ được cấp token ở endpoint token: secret và các scope được phép (như scope mapping của Keycloak). */
    private record ServiceClient(String secret, Set<String> scopes) {}

    private final ObjectMapper json = new ObjectMapper();
    private final KeyPair keys;
    private final HttpServer server;
    private final String issuer;
    private final Map<String, ServiceClient> clients = new ConcurrentHashMap<>();

    private E2eIssuer(KeyPair keys, HttpServer server) {
        this.keys = keys;
        this.server = server;
        this.issuer = "http://localhost:" + server.getAddress().getPort() + REALM_PATH;
    }

    static E2eIssuer start() throws IOException, GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        E2eIssuer issuer = new E2eIssuer(generator.generateKeyPair(), server);
        server.createContext("/", issuer::handle);
        server.start();
        return issuer;
    }

    /** Giá trị cho {@code spring.security.oauth2.resourceserver.jwt.issuer-uri}. */
    String issuerUri() {
        return issuer;
    }

    /** Giá trị cho {@code token-uri} của client registration (Policy xin token để gọi AI và Payment). */
    String tokenUri() {
        return "http://localhost:" + server.getAddress().getPort() + TOKEN_PATH;
    }

    /** Cho phép {@code clientId} xin token client credentials với {@code secret}, chỉ trong các scope đã cho. */
    void registerClient(String clientId, String secret, String... scopes) {
        clients.put(clientId, new ServiceClient(secret, Set.of(scopes)));
    }

    /**
     * Access token của một client dịch vụ (client credentials): {@code azp} = client, {@code scope} cách nhau bằng
     * dấu cách như Keycloak, Spring đổi thành authority {@code SCOPE_<scope>}.
     */
    String serviceToken(String clientId, String... scopes) {
        return userToken(clientId, "service-account-" + clientId, scopes);
    }

    /**
     * Access token của người dùng đăng nhập qua một client, như token Gateway chuyển tiếp ({@code TokenRelay}):
     * {@code azp} = client web, {@code sub} = người dùng.
     */
    String userToken(String clientId, String subject, String... scopes) {
        Instant now = Instant.now();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("sub", subject);
        claims.put("azp", clientId);
        claims.put("scope", String.join(" ", scopes));
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", now.plus(TOKEN_LIFETIME).getEpochSecond());
        claims.put("jti", UUID.randomUUID().toString());
        try {
            String signingInput = B64.encodeToString(json.writeValueAsBytes(
                            Map.of("alg", "RS256", "typ", "JWT", "kid", KEY_ID)))
                    + "." + B64.encodeToString(json.writeValueAsBytes(claims));
            Signature rsa = Signature.getInstance("SHA256withRSA");
            rsa.initSign(keys.getPrivate());
            rsa.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + B64.encodeToString(rsa.sign());
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("Không ký được token e2e", e);
        }
    }

    /**
     * Claim của token nếu đúng chữ ký, đúng {@code iss} và còn hạn; rỗng nếu không. Dùng cho stub của service khác
     * (AI) kiểm token như resource server thật.
     */
    Optional<Map<String, Object>> verify(String token) {
        String[] parts = token == null ? new String[0] : token.split("\\.");
        if (parts.length != 3) {
            return Optional.empty();
        }
        try {
            Signature rsa = Signature.getInstance("SHA256withRSA");
            rsa.initVerify(keys.getPublic());
            rsa.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!rsa.verify(Base64.getUrlDecoder().decode(parts[2]))) {
                return Optional.empty();
            }
            Map<String, Object> claims = json.readValue(
                    Base64.getUrlDecoder().decode(parts[1]), new TypeReference<Map<String, Object>>() {});
            boolean live = claims.get("exp") instanceof Number exp && exp.longValue() > Instant.now().getEpochSecond();
            return issuer.equals(claims.get("iss")) && live ? Optional.of(claims) : Optional.empty();
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.equals(JWKS_PATH)) {
            respond(exchange, 200, jwks());
        } else if (path.equals(TOKEN_PATH) && exchange.getRequestMethod().equals("POST")) {
            token(exchange);
        } else if (path.contains("/.well-known/")) {
            // Spring thử cả OIDC discovery lẫn RFC 8414; cùng một tài liệu metadata cho mọi biến thể
            respond(exchange, 200, metadata());
        } else {
            respond(exchange, 404, Map.of("error", "not_found"));
        }
    }

    /**
     * Grant client credentials (RFC 6749 mục 4.4). Xác thực client bằng {@code client_secret_basic} (mặc định của
     * Spring) hoặc {@code client_secret_post}; scope ngoài danh sách được cấp thì từ chối {@code invalid_scope} để cấu
     * hình sai lộ ra ngay ở test, không bị cắt lặng lẽ.
     */
    private void token(HttpExchange exchange) throws IOException {
        Map<String, String> form = form(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        String[] credentials = basicCredentials(exchange.getRequestHeaders().getFirst("Authorization"));
        String clientId = credentials != null ? credentials[0] : form.get("client_id");
        String secret = credentials != null ? credentials[1] : form.get("client_secret");
        ServiceClient client = clientId == null ? null : clients.get(clientId);
        if (client == null || secret == null || !MessageDigest.isEqual(
                client.secret().getBytes(StandardCharsets.UTF_8), secret.getBytes(StandardCharsets.UTF_8))) {
            respond(exchange, 401, Map.of("error", "invalid_client"));
            return;
        }
        if (!"client_credentials".equals(form.get("grant_type"))) {
            respond(exchange, 400, Map.of("error", "unsupported_grant_type"));
            return;
        }
        String requested = form.getOrDefault("scope", "").strip();
        List<String> scopes = requested.isEmpty()
                ? client.scopes().stream().sorted().toList()
                : List.of(requested.split("\\s+"));
        if (!client.scopes().containsAll(scopes)) {
            respond(exchange, 400, Map.of("error", "invalid_scope"));
            return;
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", serviceToken(clientId, scopes.toArray(String[]::new)));
        body.put("token_type", "Bearer");
        body.put("expires_in", TOKEN_LIFETIME.toSeconds());
        body.put("scope", String.join(" ", scopes));
        respond(exchange, 200, body);
    }

    /** {@code client_secret_basic}: Spring mã hóa URL id và secret trước khi ghép Base64 (RFC 6749 mục 2.3.1). */
    private static String[] basicCredentials(String header) {
        if (header == null || !header.startsWith("Basic ")) {
            return null;
        }
        String decoded = new String(Base64.getDecoder().decode(header.substring(6).strip()), StandardCharsets.UTF_8);
        int colon = decoded.indexOf(':');
        if (colon < 0) {
            return null;
        }
        return new String[] {
            URLDecoder.decode(decoded.substring(0, colon), StandardCharsets.UTF_8),
            URLDecoder.decode(decoded.substring(colon + 1), StandardCharsets.UTF_8)
        };
    }

    private static Map<String, String> form(String body) {
        Map<String, String> values = new HashMap<>();
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                values.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return values;
    }

    private Map<String, Object> metadata() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("issuer", issuer);
        metadata.put("jwks_uri", "http://localhost:" + server.getAddress().getPort() + JWKS_PATH);
        metadata.put("authorization_endpoint", issuer + "/protocol/openid-connect/auth");
        metadata.put("token_endpoint", tokenUri());
        metadata.put("grant_types_supported", List.of("client_credentials"));
        metadata.put("response_types_supported", List.of("code"));
        metadata.put("subject_types_supported", List.of("public"));
        metadata.put("id_token_signing_alg_values_supported", List.of("RS256"));
        return metadata;
    }

    private Map<String, Object> jwks() {
        RSAPublicKey publicKey = (RSAPublicKey) keys.getPublic();
        Map<String, Object> jwk = new LinkedHashMap<>();
        jwk.put("kty", "RSA");
        jwk.put("kid", KEY_ID);
        jwk.put("use", "sig");
        jwk.put("alg", "RS256");
        jwk.put("n", B64.encodeToString(unsigned(publicKey.getModulus())));
        jwk.put("e", B64.encodeToString(unsigned(publicKey.getPublicExponent())));
        return Map.of("keys", List.of(jwk));
    }

    /** JWK dùng số nguyên không dấu big-endian: bỏ byte 0 dấu mà {@link BigInteger#toByteArray()} thêm vào. */
    private static byte[] unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return bytes.length > 1 && bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }

    private void respond(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = json.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
