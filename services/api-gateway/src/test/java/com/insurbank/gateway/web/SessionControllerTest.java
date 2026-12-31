package com.insurbank.gateway.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

class SessionControllerTest {

    private static final String SUBJECT = "5d1f0c7e-3a52-4b0e-9c41-0b7a6e2f1a02";

    private final SessionController controller = new SessionController();

    @Test
    @DisplayName("Phiên trình duyệt: subject là sub trong ID token, cùng giá trị Policy ghi vào submittedBy")
    void shouldReturnSubjectOfBrowserSession() {
        OidcIdToken idToken = new OidcIdToken("id", Instant.EPOCH, Instant.EPOCH.plusSeconds(60),
                Map.of("sub", SUBJECT, "preferred_username", "reviewer"));
        // Tên của phiên có thể đổi sang preferred_username bằng cấu hình; subject thì không được đổi theo
        DefaultOidcUser user = new DefaultOidcUser(
                AuthorityUtils.createAuthorityList("SCOPE_claims:approve"), idToken, "preferred_username");
        Authentication session = new OAuth2AuthenticationToken(user, user.getAuthorities(), "keycloak");

        SessionController.SessionView view = controller.me(session);

        assertThat(view.username()).isEqualTo("reviewer");
        assertThat(view.subject()).isEqualTo(SUBJECT);
        assertThat(view.scopes()).containsExactly("claims:approve");
    }

    @Test
    @DisplayName("Client ngoài gọi bằng Bearer: subject là sub trong access token")
    void shouldReturnSubjectOfBearerToken() {
        Jwt token = Jwt.withTokenValue("t").header("alg", "none").subject(SUBJECT)
                .claim("preferred_username", "officer").build();
        Authentication bearer = new JwtAuthenticationToken(token,
                AuthorityUtils.createAuthorityList("SCOPE_claims:submit"), "officer");

        SessionController.SessionView view = controller.me(bearer);

        assertThat(view.username()).isEqualTo("officer");
        assertThat(view.subject()).isEqualTo(SUBJECT);
    }
}
