package com.insurbank.gateway.security;

import org.springframework.security.web.server.csrf.CsrfToken;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Spring Security 6 tạo CSRF token lười: chỉ khi có ai subscribe {@code Mono<CsrfToken>} thì cookie {@code XSRF-TOKEN}
 * mới được ghi. Trang tĩnh không render token phía server, nên filter này subscribe ở mọi request để JavaScript luôn
 * có cookie (kể cả ngay sau đăng nhập, khi token cũ đã bị xóa).
 */
final class CsrfCookieWebFilter implements WebFilter {

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        Mono<CsrfToken> token = exchange.getAttribute(CsrfToken.class.getName());
        return (token != null ? token.then() : Mono.<Void>empty()).then(chain.filter(exchange));
    }
}
