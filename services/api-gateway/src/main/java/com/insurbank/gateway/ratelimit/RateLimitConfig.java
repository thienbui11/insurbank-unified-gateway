package com.insurbank.gateway.ratelimit;

import org.springframework.cloud.gateway.filter.ratelimit.KeyResolver;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Rate limit Redis (token bucket của Spring Cloud Gateway) theo cặp (route, người dùng).
 *
 * <ul>
 *   <li>Người dùng = {@code sub} (tên principal của cả phiên OIDC lẫn Bearer JWT), không phải IP: nhân viên ngân
 *       hàng ngồi sau cùng NAT.
 *   <li>Có route trong khóa vì bucket của Redis rate limiter chỉ theo khóa: thiếu route thì lượt gọi Payment và lượt
 *       nộp hồ sơ ăn chung một bucket với hai cấu hình khác nhau.
 *   <li>Redis lỗi thì Spring Cloud Gateway cho qua (fail-open). Chấp nhận được: rate limit chống lạm dụng, không
 *       bảo vệ tính đúng của tiền (khác khóa Redis của Payment, nơi lỗi là fail-closed). Đúng đắn nằm ở idempotency
 *       và khóa DB phía service.
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
class RateLimitConfig {

    @Bean
    KeyResolver userPerRouteKeyResolver() {
        return exchange -> {
            Route route = exchange.getAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
            String routeId = route != null ? route.getId() : "unknown-route";
            // Không có principal: Mono rỗng, Gateway từ chối (deny-empty-key). Thực tế security đã chặn trước đó.
            return exchange.getPrincipal().map(principal -> routeId + ":" + principal.getName());
        };
    }
}
