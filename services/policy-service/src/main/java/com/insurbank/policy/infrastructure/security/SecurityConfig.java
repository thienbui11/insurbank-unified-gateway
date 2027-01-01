package com.insurbank.policy.infrastructure.security;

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
 * <p>Stateless, không session, không CSRF (API thuần bearer token, không cookie). Chỉ health/info/prometheus mở cho
 * Kubernetes và Prometheus.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET) // IT không web (consumer, job) không cần
class SecurityConfig {

    @Bean
    SecurityFilterChain apiSecurity(HttpSecurity http) throws Exception {
        return http.csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth.requestMatchers(
                                "/actuator/health/**", "/actuator/info", "/actuator/prometheus")
                        .permitAll()
                        // Chỉ tài khoản dịch vụ: bên gọi tự khai số tiền và Fraud Score. Người thì quyết định hồ sơ do
                        // người khác nộp, qua /review (ADR-0022)
                        .requestMatchers(HttpMethod.POST, "/v1/claims/*/approval")
                        .hasAuthority("SCOPE_claims:approve:auto")
                        // Hồ sơ nộp qua web (Tuần 10): người nhập nộp, người duyệt quyết định
                        .requestMatchers(HttpMethod.POST, "/v1/claims")
                        .hasAuthority("SCOPE_claims:submit")
                        // Hàng chờ duyệt: chỉ người duyệt. Không ghi phương thức vì Spring trả lời HEAD bằng hàm xử lý
                        // GET; luật chỉ ghi GET thì HEAD lọt xuống anyRequest(). Phải đứng sau luật POST ở trên
                        .requestMatchers("/v1/claims")
                        .hasAuthority("SCOPE_claims:approve")
                        .requestMatchers(HttpMethod.POST, "/v1/claims/*/review")
                        .hasAuthority("SCOPE_claims:approve")
                        // Công cụ nội bộ: nhân viên có một trong hai quyền xem được mọi hồ sơ (chưa giới hạn người nộp).
                        // Không ghi phương thức vì HEAD, như hàng chờ ở trên
                        .requestMatchers("/v1/claims/*", "/v1/claims/*/ocr")
                        .hasAnyAuthority("SCOPE_claims:submit", "SCOPE_claims:approve")
                        .anyRequest()
                        .authenticated())
                .oauth2ResourceServer(o -> o.jwt(withDefaults()))
                .build();
    }
}
