package com.insurbank.gateway.security;

import java.net.URI;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.oauth2.client.oidc.web.server.logout.OidcClientInitiatedServerLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ReactiveClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestCustomizers;
import org.springframework.security.oauth2.client.web.server.DefaultServerOAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.client.web.server.ServerOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.client.web.server.WebSessionServerOAuth2AuthorizedClientRepository;
import org.springframework.security.web.server.DelegatingServerAuthenticationEntryPoint;
import org.springframework.security.web.server.DelegatingServerAuthenticationEntryPoint.DelegateEntry;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.HttpStatusServerEntryPoint;
import org.springframework.security.web.server.authentication.RedirectServerAuthenticationEntryPoint;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.security.web.server.csrf.CookieServerCsrfTokenRepository;
import org.springframework.security.web.server.csrf.ServerCsrfTokenRequestAttributeHandler;
import org.springframework.security.web.server.savedrequest.NoOpServerRequestCache;
import org.springframework.security.web.server.util.matcher.AndServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher.MatchResult;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * Hai cách vào Gateway, hai chuỗi lọc tách biệt (thiết kế tuần 10, mục 3.4 và 7):
 *
 * <ol>
 *   <li><b>Bearer</b> ({@code /api/**} có header {@code Authorization: Bearer}): client ngoài như service account,
 *       e2e. Gateway là resource server, kiểm chữ ký và issuer như mọi service. Không phiên, không CSRF: không có
 *       cookie thì trình duyệt không thể bị lừa gửi kèm, CSRF không có gì để chống. {@code TokenRelay} để nguyên
 *       header vì principal không phải phiên đăng nhập.
 *   <li><b>Trình duyệt</b> (mọi request còn lại): Gateway là OAuth2 client (BFF). Đăng nhập Authorization Code + PKCE
 *       với Keycloak, token nằm trong phiên phía server; trình duyệt chỉ giữ cookie {@code SESSION} HttpOnly,
 *       SameSite=Lax. Vì cookie tự đi kèm nên request đổi trạng thái phải có CSRF token (cookie {@code XSRF-TOKEN}
 *       JavaScript đọc được, gửi lại trong header {@code X-XSRF-TOKEN}).
 * </ol>
 *
 * <p>Gateway chỉ kiểm "đã đăng nhập"; quyền theo scope ({@code claims:submit}, {@code claims:approve}) do Policy và
 * Payment tự kiểm trên token được chuyển xuống (zero trust: gọi thẳng service cũng không bỏ qua được).
 */
@Configuration(proxyBeanMethods = false)
@EnableWebFluxSecurity
class SecurityConfig {

    static final String REGISTRATION_ID = "keycloak";
    static final String LOGIN_PATH = "/oauth2/authorization/" + REGISTRATION_ID;

    @Bean
    @Order(1)
    SecurityWebFilterChain bearerApi(ServerHttpSecurity http) {
        return http.securityMatcher(new AndServerWebExchangeMatcher(
                        ServerWebExchangeMatchers.pathMatchers("/api/**"), SecurityConfig::hasBearerToken))
                .authorizeExchange(exchanges -> exchanges.anyExchange().authenticated())
                .oauth2ResourceServer(resourceServer -> resourceServer.jwt(Customizer.withDefaults()))
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                .requestCache(cache -> cache.requestCache(NoOpServerRequestCache.getInstance()))
                .build();
    }

    @Bean
    @Order(2)
    SecurityWebFilterChain browser(
            ServerHttpSecurity http,
            ReactiveClientRegistrationRepository registrations,
            @Value("${spring.security.oauth2.client.provider.keycloak.issuer-uri}") String issuerUri) {
        return http.authorizeExchange(exchanges -> exchanges
                        .pathMatchers("/actuator/health/**", "/actuator/info", "/actuator/prometheus")
                        .permitAll()
                        .anyExchange()
                        .authenticated())
                .oauth2Login(login -> login.authorizationRequestResolver(pkceResolver(registrations)))
                .exceptionHandling(errors -> errors.authenticationEntryPoint(entryPoint()))
                .csrf(csrf -> csrf.csrfTokenRepository(CookieServerCsrfTokenRepository.withHttpOnlyFalse())
                        // JavaScript gửi nguyên giá trị cookie: không dùng bản XOR (chống BREACH chỉ cần khi token
                        // nằm trong thân response, ở đây token nằm trong cookie)
                        .csrfTokenRequestHandler(new ServerCsrfTokenRequestAttributeHandler()))
                .addFilterAfter(new CsrfCookieWebFilter(), SecurityWebFiltersOrder.CSRF)
                .logout(logout -> logout.logoutSuccessHandler(keycloakLogout(registrations)))
                .headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(contentSecurityPolicy(issuerUri))))
                .build();
    }

    /**
     * Token OAuth2 của người dùng nằm trong phiên web (không phải bảng trong bộ nhớ theo tên người dùng mặc định):
     * đăng xuất hay hết phiên thì token mất theo, hai trình duyệt của cùng người dùng không dùng chung token.
     */
    @Bean
    ServerOAuth2AuthorizedClientRepository authorizedClientRepository() {
        return new WebSessionServerOAuth2AuthorizedClientRepository();
    }

    private static Mono<MatchResult> hasBearerToken(ServerWebExchange exchange) {
        String authorization = exchange.getRequest().getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        return authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                ? MatchResult.match()
                : MatchResult.notMatch();
    }

    /** Keycloak bắt PKCE (S256) cả với client có secret: mã ủy quyền bị chặn giữa đường cũng không đổi được token. */
    private static DefaultServerOAuth2AuthorizationRequestResolver pkceResolver(
            ReactiveClientRegistrationRepository registrations) {
        DefaultServerOAuth2AuthorizationRequestResolver resolver =
                new DefaultServerOAuth2AuthorizationRequestResolver(registrations);
        resolver.setAuthorizationRequestCustomizer(OAuth2AuthorizationRequestCustomizers.withPkce());
        return resolver;
    }

    /** API trả 401 để JavaScript tự quyết (về trang đăng nhập); trang thì chuyển thẳng sang Keycloak. */
    private static DelegatingServerAuthenticationEntryPoint entryPoint() {
        ServerWebExchangeMatcher api = ServerWebExchangeMatchers.pathMatchers("/api/**");
        DelegatingServerAuthenticationEntryPoint entryPoint = new DelegatingServerAuthenticationEntryPoint(
                new DelegateEntry(api, new HttpStatusServerEntryPoint(HttpStatus.UNAUTHORIZED)));
        entryPoint.setDefaultEntryPoint(new RedirectServerAuthenticationEntryPoint(LOGIN_PATH));
        return entryPoint;
    }

    /** Đăng xuất cả phiên Keycloak (RP-initiated logout), không chỉ phiên Gateway: đổi người dùng demo được ngay. */
    private static OidcClientInitiatedServerLogoutSuccessHandler keycloakLogout(
            ReactiveClientRegistrationRepository registrations) {
        OidcClientInitiatedServerLogoutSuccessHandler handler =
                new OidcClientInitiatedServerLogoutSuccessHandler(registrations);
        handler.setPostLogoutRedirectUri("{baseUrl}/");
        return handler;
    }

    /**
     * CSP cho trang tĩnh: chỉ script/style cùng nguồn, không inline. Lớp phòng thủ thứ hai sau việc trang chỉ gán
     * {@code textContent} cho dữ liệu từ OCR/AI (văn bản hóa đơn là dữ liệu không tin cậy, ca E3).
     * {@code form-action} gồm issuer vì form đăng xuất chuyển hướng sang Keycloak.
     */
    static String contentSecurityPolicy(String issuerUri) {
        URI issuer = URI.create(issuerUri);
        String issuerOrigin = issuer.getScheme() + "://" + issuer.getAuthority();
        return "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' blob: data:; "
                + "connect-src 'self'; object-src 'none'; base-uri 'self'; frame-ancestors 'none'; "
                + "form-action 'self' " + issuerOrigin;
    }
}
