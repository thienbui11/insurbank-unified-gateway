package com.insurbank.gateway.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;

/**
 * Keycloak giả cho IT của Gateway: đủ phần OIDC mà Spring Security dùng (discovery, JWKS, authorization endpoint,
 * token endpoint với client secret + PKCE, userinfo, end-session). Không có màn hình đăng nhập: authorization
 * endpoint đăng nhập ngay người dùng test đã chọn bằng {@link #nextLogin} rồi chuyển về Gateway kèm mã.
 *
 * <p>Ký RS256 bằng khóa sinh lúc chạy, không thêm thư viện JWT (như {@code E2eIssuer} của tests/e2e).
 */
public final class FakeKeycloak implements AutoCloseable {

    public static final String CLIENT_ID = "insurbank-web";
    public static final String CLIENT_SECRET = "it-gateway-secret";
    private static final String REALM_PATH = "/realms/insurbank";
    private static final String OIDC = REALM_PATH + "/protocol/openid-connect";
    private static final String KEY_ID = "it-rs256";
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final ObjectMapper json = new ObjectMapper();
    private final KeyPair keys;
    private final HttpServer server;
    private final String issuer;
    private final Map<String, PendingCode> codes = new ConcurrentHashMap<>();
    private final Map<String, User> accessTokens = new ConcurrentHashMap<>();
    private final List<Map<String, String>> tokenRequests = new CopyOnWriteArrayList<>();
    private final List<Map<String, String>> logoutRequests = new CopyOnWriteArrayList<>();
    private volatile User nextUser;

    private FakeKeycloak(KeyPair keys, HttpServer server) {
        this.keys = keys;
        this.server = server;
        this.issuer = "http://localhost:" + server.getAddress().getPort() + REALM_PATH;
    }

    public static FakeKeycloak start() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            FakeKeycloak keycloak = new FakeKeycloak(rsaKeyPair(), server);
            server.createContext("/", keycloak::handle);
            server.start();
            return keycloak;
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("Không khởi động được Keycloak giả", e);
        }
    }

    public String issuer() {
        return issuer;
    }

    /** Người dùng mà lần đi qua authorization endpoint kế tiếp sẽ đăng nhập; {@code sub} = "sub-" + username. */
    public void nextLogin(String username, String... scopes) {
        nextUser = new User("sub-" + username, username, List.of(scopes));
    }

    /** Access token kiểu client credentials (không qua đăng nhập) cho client ngoài gọi bằng Bearer. */
    public String serviceToken(String clientId, String... scopes) {
        return accessToken(new User("service-account-" + clientId, null, List.of(scopes)), clientId,
                Instant.now().plus(Duration.ofMinutes(5)), keys.getPrivate());
    }

    public String expiredServiceToken(String clientId) {
        return accessToken(new User("service-account-" + clientId, null, List.of()), clientId,
                Instant.now().minus(Duration.ofMinutes(10)), keys.getPrivate());
    }

    /** Token có chữ ký hợp lệ về hình thức nhưng bằng khóa lạ (kẻ tấn công tự ký). */
    public String forgedServiceToken(String clientId, String... scopes) {
        try {
            return accessToken(new User("service-account-" + clientId, null, List.of(scopes)), clientId,
                    Instant.now().plus(Duration.ofMinutes(5)), rsaKeyPair().getPrivate());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Access token đã cấp cho người dùng qua đăng nhập (để so với header Gateway gửi xuống service). */
    public String accessTokenOf(String username) {
        return accessTokens.entrySet().stream()
                .filter(e -> username.equals(e.getValue().username()))
                .map(Map.Entry::getKey)
                .reduce((first, second) -> second)
                .orElseThrow(() -> new IllegalStateException("Chưa cấp token cho " + username));
    }

    public List<Map<String, String>> tokenRequests() {
        return List.copyOf(tokenRequests);
    }

    public List<Map<String, String>> logoutRequests() {
        return List.copyOf(logoutRequests);
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (path.contains("/.well-known/")) {
                respond(exchange, 200, metadata());
            } else if (path.equals(OIDC + "/certs")) {
                respond(exchange, 200, jwks());
            } else if (path.equals(OIDC + "/auth")) {
                authorize(exchange);
            } else if (path.equals(OIDC + "/token")) {
                token(exchange);
            } else if (path.equals(OIDC + "/userinfo")) {
                userinfo(exchange);
            } else if (path.equals(OIDC + "/logout")) {
                logoutRequests.add(query(exchange.getRequestURI().getRawQuery()));
                respond(exchange, 200, Map.of("loggedOut", true));
            } else {
                respond(exchange, 404, Map.of("error", "not_found"));
            }
        }
    }

    private Map<String, Object> metadata() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("issuer", issuer);
        metadata.put("authorization_endpoint", issuer + "/protocol/openid-connect/auth");
        metadata.put("token_endpoint", issuer + "/protocol/openid-connect/token");
        metadata.put("userinfo_endpoint", issuer + "/protocol/openid-connect/userinfo");
        metadata.put("end_session_endpoint", issuer + "/protocol/openid-connect/logout");
        metadata.put("jwks_uri", issuer + "/protocol/openid-connect/certs");
        metadata.put("response_types_supported", List.of("code"));
        metadata.put("grant_types_supported", List.of("authorization_code", "refresh_token", "client_credentials"));
        metadata.put("subject_types_supported", List.of("public"));
        metadata.put("id_token_signing_alg_values_supported", List.of("RS256"));
        metadata.put("token_endpoint_auth_methods_supported", List.of("client_secret_basic"));
        metadata.put("code_challenge_methods_supported", List.of("S256"));
        metadata.put("scopes_supported", List.of("openid", "profile"));
        return metadata;
    }

    /** Đăng nhập ngay người dùng đã chọn, nhớ nonce và code_challenge để đối chiếu ở token endpoint. */
    private void authorize(HttpExchange exchange) throws IOException {
        Map<String, String> params = query(exchange.getRequestURI().getRawQuery());
        User user = nextUser;
        if (user == null || !CLIENT_ID.equals(params.get("client_id"))) {
            respond(exchange, 400, Map.of("error", "invalid_request"));
            return;
        }
        String code = UUID.randomUUID().toString();
        codes.put(code, new PendingCode(user, params.get("redirect_uri"), params.get("nonce"),
                params.get("code_challenge"), params.get("code_challenge_method")));
        String location = params.get("redirect_uri") + "?code=" + code + "&state="
                + URLEncoder.encode(params.get("state"), StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(302, -1);
    }

    private void token(HttpExchange exchange) throws IOException {
        Map<String, String> form = query(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        tokenRequests.add(form);
        if (!validClient(exchange.getRequestHeaders().getFirst("Authorization"))) {
            respond(exchange, 401, Map.of("error", "invalid_client"));
            return;
        }
        PendingCode pending = codes.remove(form.getOrDefault("code", ""));
        if (!"authorization_code".equals(form.get("grant_type"))
                || pending == null
                || !pending.redirectUri().equals(form.get("redirect_uri"))
                || !pkceMatches(pending, form.get("code_verifier"))) {
            respond(exchange, 400, Map.of("error", "invalid_grant"));
            return;
        }
        Instant now = Instant.now();
        String accessToken = accessToken(pending.user(), CLIENT_ID, now.plus(Duration.ofMinutes(5)), keys.getPrivate());
        accessTokens.put(accessToken, pending.user());
        Map<String, Object> idClaims = new LinkedHashMap<>();
        idClaims.put("iss", issuer);
        idClaims.put("sub", pending.user().sub());
        idClaims.put("aud", CLIENT_ID);
        idClaims.put("azp", CLIENT_ID);
        idClaims.put("nonce", pending.nonce());
        idClaims.put("preferred_username", pending.user().username());
        idClaims.put("iat", now.getEpochSecond());
        idClaims.put("auth_time", now.getEpochSecond());
        idClaims.put("exp", now.plus(Duration.ofMinutes(5)).getEpochSecond());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("access_token", accessToken);
        body.put("token_type", "Bearer");
        body.put("expires_in", 300);
        body.put("id_token", sign(idClaims, keys.getPrivate()));
        body.put("scope", scope(pending.user()));
        respond(exchange, 200, body);
    }

    private void userinfo(HttpExchange exchange) throws IOException {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        User user = authorization != null && authorization.startsWith("Bearer ")
                ? accessTokens.get(authorization.substring(7))
                : null;
        if (user == null) {
            respond(exchange, 401, Map.of("error", "invalid_token"));
            return;
        }
        respond(exchange, 200, Map.of("sub", user.sub(), "preferred_username", user.username()));
    }

    private boolean validClient(String authorization) {
        String expected = "Basic " + Base64.getEncoder().encodeToString(
                (CLIENT_ID + ":" + CLIENT_SECRET).getBytes(StandardCharsets.UTF_8));
        return expected.equals(authorization);
    }

    /** RFC 7636: code_challenge = BASE64URL(SHA-256(code_verifier)); Keycloak thật bắt S256 cho client này. */
    private static boolean pkceMatches(PendingCode pending, String verifier) {
        if (!"S256".equals(pending.challengeMethod()) || pending.challenge() == null || verifier == null) {
            return false;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return B64.encodeToString(digest).equals(pending.challenge());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private String accessToken(User user, String clientId, Instant expiresAt, PrivateKey signingKey) {
        Instant now = Instant.now();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("sub", user.sub());
        claims.put("azp", clientId);
        claims.put("scope", scope(user));
        if (user.username() != null) {
            claims.put("preferred_username", user.username());
        }
        claims.put("iat", Math.min(now.getEpochSecond(), expiresAt.getEpochSecond() - 60));
        claims.put("exp", expiresAt.getEpochSecond());
        claims.put("jti", UUID.randomUUID().toString());
        return sign(claims, signingKey);
    }

    private static String scope(User user) {
        // Người dùng đăng nhập: thêm openid, profile như Keycloak; client credentials chỉ có scope được cấp
        return String.join(" ", user.username() != null
                ? Stream.concat(Stream.of("openid", "profile"), user.scopes().stream()).toList()
                : user.scopes());
    }

    private String sign(Map<String, Object> claims, PrivateKey signingKey) {
        try {
            String signingInput = B64.encodeToString(json.writeValueAsBytes(
                            Map.of("alg", "RS256", "typ", "JWT", "kid", KEY_ID)))
                    + "." + B64.encodeToString(json.writeValueAsBytes(claims));
            Signature rsa = Signature.getInstance("SHA256withRSA");
            rsa.initSign(signingKey);
            rsa.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + B64.encodeToString(rsa.sign());
        } catch (IOException | GeneralSecurityException e) {
            throw new IllegalStateException("Không ký được token", e);
        }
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

    private static byte[] unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return bytes.length > 1 && bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes;
    }

    private static KeyPair rsaKeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    static Map<String, String> query(String raw) {
        Map<String, String> params = new LinkedHashMap<>();
        if (raw == null || raw.isEmpty()) {
            return params;
        }
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
            String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            params.put(key, value);
        }
        return params;
    }

    private void respond(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = json.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private record User(String sub, String username, List<String> scopes) {}

    private record PendingCode(User user, String redirectUri, String nonce, String challenge, String challengeMethod) {}
}
