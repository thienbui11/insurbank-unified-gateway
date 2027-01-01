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
 * <p>Mỗi nhóm endpoint đòi scope riêng, cấp qua vai trò trong Keycloak: thu tay kỳ phí (ADR-0013) cần
 * {@code payments:collect}, hai endpoint phục vụ bồi thường (Tuần 10) cần scope đọc hành vi hoặc scope hồ sơ, chi lại
 * khoản bồi thường thất bại (ADR-0023) cần {@code claims:approve}: người nộp hồ sơ không tự chi được. Người nhập hay duyệt
 * hồ sơ bồi thường đăng nhập qua cùng Gateway nhưng không trừ được tiền của khách (tách nhiệm vụ).
 *
 * <p>Endpoint chưa liệt kê ở đây chỉ cần token hợp lệ: thêm endpoint chạm tới tiền thì phải thêm luật và test 403.
 * Luật cho API đọc không ghi phương thức: Spring trả lời HEAD bằng hàm xử lý GET, nên luật chỉ ghi GET thì HEAD lọt
 * xuống {@code anyRequest()}.
 *
 * <p>Stateless, không session, không CSRF (API thuần bearer token, không cookie). Chỉ health/info/prometheus mở cho
 * Kubernetes và Prometheus.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET) // IT không web (consumer, job) không cần
class SecurityConfig {

    static final String SCOPE_PAYMENTS_COLLECT = "SCOPE_payments:collect";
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
                        // Thu tay kỳ phí và tra kết quả (ADR-0013): mọi method dưới /v1/payments, kể cả endpoint thêm sau
                        .requestMatchers("/v1/payments", "/v1/payments/**")
                        .hasAuthority(SCOPE_PAYMENTS_COLLECT)
                        // Đặc trưng hành vi tài khoản: chỉ Policy Service (client credentials), không người dùng nào
                        .requestMatchers("/v1/accounts/*/behavior-features")
                        .hasAuthority(SCOPE_BEHAVIOR_READ)
                        // Chi lại khoản đã thất bại (ADR-0023): chỉ người duyệt. Mọi POST, kể cả endpoint thêm sau
                        .requestMatchers(HttpMethod.POST, "/v1/disbursements", "/v1/disbursements/**")
                        .hasAuthority(SCOPE_CLAIMS_APPROVE)
                        // Trạng thái chi theo claim: nhân viên nộp hoặc duyệt hồ sơ (trang web qua Gateway). Phải đứng
                        // sau luật POST ở trên, nếu không người nộp qua được cả POST
                        .requestMatchers("/v1/disbursements")
                        .hasAnyAuthority(SCOPE_CLAIMS_SUBMIT, SCOPE_CLAIMS_APPROVE)
                        .anyRequest()
                        .authenticated())
                .oauth2ResourceServer(o -> o.jwt(withDefaults()))
                .build();
    }
}
