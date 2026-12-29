package com.insurbank.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Kiểm file realm {@code infra/keycloak/insurbank-realm.json}: đây là mô hình phân quyền của cả hệ thống (ai có
 * {@code claims:approve}), sửa nhầm một dòng là người nhập hồ sơ tự duyệt được tiền. Unit test, không cần Docker;
 * hành vi thật của Keycloak 26.8 với file này đã kiểm tay khi làm 10b (token officer chỉ có {@code claims:submit}) và
 * ngày 24/12/2026 (xóa rồi tạo lại container: {@code sub} của {@code policy-service} giữ nguyên, scope không đổi).
 */
class KeycloakRealmTest {

    private static final Path REALM = Path.of("..", "..", "infra", "keycloak", "insurbank-realm.json");

    private final JsonNode realm = read();

    @Test
    @DisplayName("Scope claims:* chỉ vào token của người có role tương ứng (client scope có role scope mapping)")
    void shouldGrantClaimScopesOnlyThroughRoles() {
        assertThat(scopeMappingRoles("claims:submit")).containsExactly("claims-submitter");
        assertThat(scopeMappingRoles("claims:approve")).containsExactly("claims-approver");
        assertThat(texts(user("officer").path("realmRoles"))).containsExactly("claims-submitter");
        assertThat(texts(user("reviewer").path("realmRoles"))).containsExactlyInAnyOrder("claims-submitter", "claims-approver");
    }

    @Test
    @DisplayName("Scope duyệt máy với máy không có trong realm: người giữ nó tự chi được một mình qua /approval (ADR-0022)")
    void shouldNotOfferAutomaticApprovalScope() {
        assertThat(realm.toString()).doesNotContain("claims:approve:auto");
    }

    @Test
    @DisplayName("Scope payments:collect (thu tay, ADR-0013) chỉ qua role payments-collector; người nhập và duyệt hồ sơ không có")
    void shouldGrantCollectScopeOnlyToPaymentCollectors() {
        assertThat(texts(realm.path("roles").path("realm"), "name")).contains("payments-collector");
        assertThat(scopeMappingRoles("payments:collect")).containsExactly("payments-collector");
        assertThat(texts(client("insurbank-web").path("defaultClientScopes"))).contains("payments:collect");
        assertThat(realm.path("users")).allSatisfy(user ->
                assertThat(texts(user.path("realmRoles"))).doesNotContain("payments-collector"));
    }

    @Test
    @DisplayName("Client web: chỉ Authorization Code + PKCE S256, có secret, chỉ một redirect URI về Gateway")
    void shouldKeepWebClientOnAuthorizationCodeWithPkce() {
        JsonNode web = client("insurbank-web");

        assertThat(web.path("publicClient").asBoolean()).isFalse();
        assertThat(web.path("standardFlowEnabled").asBoolean()).isTrue();
        assertThat(web.path("directAccessGrantsEnabled").asBoolean()).as("không cho đăng nhập bằng mật khẩu qua API").isFalse();
        assertThat(web.path("implicitFlowEnabled").asBoolean()).isFalse();
        assertThat(web.path("serviceAccountsEnabled").asBoolean()).isFalse();
        assertThat(web.path("attributes").path("pkce.code.challenge.method").asText()).isEqualTo("S256");
        assertThat(texts(web.path("redirectUris"))).containsExactly("http://localhost:8080/login/oauth2/code/keycloak");
    }

    @Test
    @DisplayName("Client policy-service: chỉ client credentials, chỉ scope đọc đặc trưng hành vi")
    void shouldLimitPolicyServiceToBehaviorScope() {
        JsonNode policy = client("policy-service");

        assertThat(policy.path("serviceAccountsEnabled").asBoolean()).isTrue();
        assertThat(policy.path("standardFlowEnabled").asBoolean()).isFalse();
        assertThat(policy.path("directAccessGrantsEnabled").asBoolean()).isFalse();
        assertThat(texts(policy.path("defaultClientScopes"))).containsExactlyInAnyOrder("basic", "accounts:behavior:read");
        assertThat(texts(policy.path("optionalClientScopes"))).isEmpty();
    }

    @Test
    @DisplayName("Token vẫn có sub: realm tự liệt kê clientScopes nên phải khai báo lại scope basic của Keycloak")
    void shouldKeepSubjectClaimMapper() {
        JsonNode basic = clientScope("basic");

        assertThat(StreamSupport.stream(basic.path("protocolMappers").spliterator(), false)
                        .map(mapper -> mapper.path("protocolMapper").asText()))
                .contains("oidc-sub-mapper");
        assertThat(texts(client("insurbank-web").path("defaultClientScopes"))).contains("basic");
    }

    @Test
    @DisplayName("sub cố định: container Keycloak không có volume, id sinh ngẫu nhiên là mất chủ sở hữu job OCR sau mỗi lần tạo lại")
    void shouldPinUserIdsSoSubjectsSurviveContainerRecreation() {
        assertThat(StreamSupport.stream(realm.path("users").spliterator(), false)
                        .collect(Collectors.toMap(user -> user.path("username").asText(), user -> user.path("id").asText())))
                .as("đổi một id là đổi sub: AI coi Policy là chủ khác, submitted_by/reviewed_by trỏ sai người")
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "officer", "5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a01",
                        "reviewer", "5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a02",
                        "service-account-policy-service", "5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a03"));
    }

    @Test
    @DisplayName("Mọi client có tài khoản dịch vụ đều khai báo người dùng dịch vụ, không vai trò, không mật khẩu")
    void shouldDeclareServiceAccountUsersWithoutExtraRights() {
        List<String> serviceClients = StreamSupport.stream(realm.path("clients").spliterator(), false)
                .filter(client -> client.path("serviceAccountsEnabled").asBoolean())
                .map(client -> client.path("clientId").asText())
                .toList();

        assertThat(serviceClients).containsExactly("policy-service").allSatisfy(clientId -> {
            JsonNode account = find(realm.path("users"), "serviceAccountClientId", clientId);
            assertThat(account.path("username").asText()).isEqualTo("service-account-" + clientId);
            assertThat(account.path("enabled").asBoolean()).isTrue();
            assertThat(account.has("realmRoles")).isFalse();
            assertThat(account.has("clientRoles")).isFalse();
            assertThat(account.has("credentials")).isFalse();
        });
    }

    @Test
    @DisplayName("Không có secret hay mật khẩu nào nằm trong repo: chỉ placeholder ${...} lấy từ .env")
    void shouldContainOnlySecretPlaceholders() {
        List<String> sensitive = new ArrayList<>();
        realm.path("clients").forEach(client -> {
            if (client.has("secret")) {
                sensitive.add(client.path("secret").asText());
            }
        });
        realm.path("users").forEach(user -> user.path("credentials").forEach(credential ->
                sensitive.add(credential.path("value").asText())));

        assertThat(sensitive).hasSize(4).allMatch(value -> value.matches("^\\$\\{[A-Z_]+}$"));
    }

    private List<String> scopeMappingRoles(String clientScope) {
        return StreamSupport.stream(realm.path("scopeMappings").spliterator(), false)
                .filter(mapping -> clientScope.equals(mapping.path("clientScope").asText()))
                .flatMap(mapping -> texts(mapping.path("roles")).stream())
                .toList();
    }

    private JsonNode client(String clientId) {
        return find(realm.path("clients"), "clientId", clientId);
    }

    private JsonNode clientScope(String name) {
        return find(realm.path("clientScopes"), "name", name);
    }

    private JsonNode user(String username) {
        return find(realm.path("users"), "username", username);
    }

    private static JsonNode find(JsonNode array, String field, String value) {
        return StreamSupport.stream(array.spliterator(), false)
                .filter(node -> value.equals(node.path(field).asText()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Không thấy " + field + "=" + value));
    }

    private static List<String> texts(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).map(JsonNode::asText).toList();
    }

    private static List<String> texts(JsonNode array, String field) {
        return StreamSupport.stream(array.spliterator(), false).map(node -> node.path(field).asText()).toList();
    }

    private static JsonNode read() {
        try {
            return new ObjectMapper().readTree(REALM.toFile());
        } catch (IOException e) {
            throw new IllegalStateException("Không đọc được " + REALM.toAbsolutePath(), e);
        }
    }
}
