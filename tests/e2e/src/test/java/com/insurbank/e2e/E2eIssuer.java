package com.insurbank.e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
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

/**
 * Nhà phát hành token OAuth2 tối giản cho e2e, thay cho Keycloak: phục vụ OIDC discovery và JWKS, ký access token
 * RS256 bằng khóa RSA sinh lúc chạy.
 *
 * <p>Service không biết mình đang chạy test: chúng chỉ nhận {@code issuer-uri} qua tham số dòng lệnh, tự tải
 * discovery và JWKS rồi kiểm chữ ký, {@code iss}, {@code exp} như với Keycloak thật. Không thêm thư viện JWT cho
 * test: JWS RS256 chỉ là {@code base64url(header).base64url(payload)} ký {@code SHA256withRSA}.
 */
final class E2eIssuer implements AutoCloseable {

    private static final String REALM_PATH = "/realms/e2e";
    private static final String JWKS_PATH = REALM_PATH + "/protocol/openid-connect/certs";
    private static final String KEY_ID = "e2e-rs256";
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    private final ObjectMapper json = new ObjectMapper();
    private final KeyPair keys;
    private final HttpServer server;
    private final String issuer;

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

    /**
     * Access token của một client dịch vụ (client credentials): {@code azp} = client, {@code scope} cách nhau bằng
     * dấu cách như Keycloak, Spring đổi thành authority {@code SCOPE_<scope>}.
     */
    String serviceToken(String clientId, String... scopes) {
        Instant now = Instant.now();
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("iss", issuer);
        claims.put("sub", "service-account-" + clientId);
        claims.put("azp", clientId);
        claims.put("scope", String.join(" ", scopes));
        claims.put("iat", now.getEpochSecond());
        claims.put("exp", now.plus(Duration.ofHours(1)).getEpochSecond());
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

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.equals(JWKS_PATH)) {
            respond(exchange, 200, jwks());
        } else if (path.contains("/.well-known/")) {
            // Spring thử cả OIDC discovery lẫn RFC 8414; cùng một tài liệu metadata cho mọi biến thể
            respond(exchange, 200, metadata());
        } else {
            respond(exchange, 404, Map.of("error", "not_found"));
        }
    }

    private Map<String, Object> metadata() {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("issuer", issuer);
        metadata.put("jwks_uri", "http://localhost:" + server.getAddress().getPort() + JWKS_PATH);
        metadata.put("authorization_endpoint", issuer + "/protocol/openid-connect/auth");
        metadata.put("token_endpoint", issuer + "/protocol/openid-connect/token");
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
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
