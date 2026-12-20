package com.insurbank.payment.infrastructure.security;

import static org.springframework.security.config.Customizer.withDefaults;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;

/**
 * Resource server JWT. Gateway đã xác thực, nhưng service vẫn tự kiểm tra token (zero trust giữa các service): gọi
 * thẳng vào pod mà không qua Gateway cũng không bỏ qua được xác thực.
 *
 * <p>Hai endpoint phục vụ bồi thường (Tuần 10) đòi scope riêng; các endpoint còn lại chỉ cần token hợp lệ.
 *
 * <p>Stateless, không session, không CSRF (API thuần bearer token, không cookie). Chỉ health/info/prometheus mở cho
 * Kubernetes và Prometheus.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET) // IT không web (consumer, job) không cần
class SecurityConfig {

    static final String SCOPE_BEHAVIOR_READ = "SCOPE_accounts:behavior:read";
    static final String SCOPE_CLAIMS_SUBMIT = "SCOPE_claims:submit";
    static final String SCOPE_CLAIMS_APPROVE = "SCOPE_claims:approve";

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.requestMatchers(
                                "/actuator/health/**", "/actuator/info", "/actuator/prometheus")
                        .permitAll()
                        // Đặc trưng hành vi tài khoản: chỉ Policy Service (client credentials), không người dùng nào
                        .requestMatchers(HttpMethod.GET, "/v1/accounts/*/behavior-features")
                        .hasAuthority(SCOPE_BEHAVIOR_READ)
                        // Trạng thái chi theo claim: nhân viên nộp hoặc duyệt hồ sơ (trang web qua Gateway)
                        .requestMatchers(HttpMethod.GET, "/v1/disbursements")
                        .hasAnyAuthority(SCOPE_CLAIMS_SUBMIT, SCOPE_CLAIMS_APPROVE)
                        .anyRequest()
                        .authenticated())
                .oauth2ResourceServer(o -> o.jwt(withDefaults()))
                .build();
    }
}
