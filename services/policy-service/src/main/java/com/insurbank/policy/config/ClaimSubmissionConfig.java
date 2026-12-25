package com.insurbank.policy.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.policy.adapter.out.ai.AiServiceClient;
import com.insurbank.policy.adapter.out.ai.ClaimAssessmentJson;
import com.insurbank.policy.adapter.out.payment.PaymentBehaviorClient;
import com.insurbank.policy.application.port.in.ProcessClaimSubmissionsUseCase;
import com.insurbank.policy.application.port.in.ReviewClaimUseCase;
import com.insurbank.policy.application.port.in.SubmitClaimUseCase;
import com.insurbank.policy.application.port.out.BehaviorFeaturesPort;
import com.insurbank.policy.application.port.out.ClaimLimitPersistencePort;
import com.insurbank.policy.application.port.out.ClaimPersistencePort;
import com.insurbank.policy.application.port.out.ClaimSubmissionPersistencePort;
import com.insurbank.policy.application.port.out.ExternalServiceUnavailableException;
import com.insurbank.policy.application.port.out.IdGenerator;
import com.insurbank.policy.application.port.out.PolicyPersistencePort;
import com.insurbank.policy.application.service.ClaimDecisionCore;
import com.insurbank.policy.application.service.ClaimSubmissionQueryService;
import com.insurbank.policy.application.service.ClaimSubmissionSettings;
import com.insurbank.policy.application.service.ProcessClaimSubmissionsService;
import com.insurbank.policy.application.service.ReviewClaimService;
import com.insurbank.policy.application.service.SubmitClaimService;
import com.insurbank.policy.domain.model.SubmissionRetryPolicy;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.BufferingClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.ClientCredentialsOAuth2AuthorizedClientProvider;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.endpoint.RestClientClientCredentialsTokenResponseClient;
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.web.client.OAuth2ClientHttpRequestInterceptor;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

/**
 * Hồ sơ bồi thường nộp qua web (Tuần 10): use case, job, client AI và Payment.
 *
 * <p>Client HTTP gọi dịch vụ khác bằng token client-credentials của chính Policy (registration
 * {@code policy-service}), không chuyển tiếp token của người dùng: job nền không có người dùng, và AI ghi chủ sở hữu job
 * OCR theo token nên mọi lời gọi phải cùng một danh tính. Token được cache tới khi hết hạn.
 */
@Configuration(proxyBeanMethods = false)
class ClaimSubmissionConfig {

    static final String REGISTRATION_ID = "policy-service";
    private static final int TX_TIMEOUT_SECONDS = 10;

    // ------------------------------------------------------------------ use case

    @Bean
    ClaimSubmissionSettings claimSubmissionSettings(
            @Value("${insurbank.claim-submission.lease:3m}") Duration lease,
            @Value("${insurbank.claim-submission.backoff:10s,30s,2m,10m}") List<Duration> backoff,
            @Value("${insurbank.claim-submission.max-attempts:8}") int maxAttempts,
            @Value("${insurbank.claim-submission.behavior-max-attempts:3}") int behaviorMaxAttempts,
            @Value("${insurbank.premium-collection.business-zone:Asia/Ho_Chi_Minh}") ZoneId businessZone) {
        // Chờ giữa các lần hỏi Payment trong một lượt: 1 s, 2 s, 4 s...
        List<Duration> behaviorDelays = new ArrayList<>();
        for (int i = 1; i < behaviorMaxAttempts; i++) {
            behaviorDelays.add(Duration.ofSeconds(1L << (i - 1)));
        }
        return new ClaimSubmissionSettings(
                lease, new SubmissionRetryPolicy(backoff, maxAttempts), behaviorDelays, businessZone);
    }

    @Bean
    SubmitClaimUseCase submitClaimUseCase(
            PolicyPersistencePort policies,
            ClaimSubmissionPersistencePort submissions,
            AiServiceClient ai,
            IdGenerator ids,
            Clock clock,
            ClaimSubmissionSettings settings,
            PlatformTransactionManager txManager) {
        return new SubmitClaimService(
                policies, submissions, ai, ids, clock, settings.businessZone(), writeTx(txManager));
    }

    @Bean
    ProcessClaimSubmissionsUseCase processClaimSubmissionsUseCase(
            ClaimSubmissionPersistencePort submissions,
            PolicyPersistencePort policies,
            ClaimLimitPersistencePort limits,
            ClaimPersistencePort claims,
            AiServiceClient ai,
            BehaviorFeaturesPort behavior,
            ClaimDecisionCore core,
            IdGenerator ids,
            Clock clock,
            ClaimSubmissionSettings settings,
            PlatformTransactionManager txManager) {
        return new ProcessClaimSubmissionsService(submissions, policies, limits, claims, ai, ai, behavior, core, ids,
                clock, writeTx(txManager), settings, duration -> Thread.sleep(duration));
    }

    @Bean
    ReviewClaimUseCase reviewClaimUseCase(
            ClaimSubmissionPersistencePort submissions,
            ClaimPersistencePort claims,
            ClaimDecisionCore core,
            Clock clock,
            PlatformTransactionManager txManager) {
        return new ReviewClaimService(submissions, claims, core, clock, writeTx(txManager));
    }

    @Bean
    ClaimSubmissionQueryService claimSubmissionQueryService(
            ClaimSubmissionPersistencePort submissions, ClaimPersistencePort claims, AiServiceClient ai) {
        return new ClaimSubmissionQueryService(submissions, claims, ai);
    }

    // ------------------------------------------------------------------ client dịch vụ khác

    /**
     * Lấy và cache token client-credentials ngoài request web ({@code AuthorizedClientService...}: job nền không có
     * {@code HttpServletRequest}). Gọi endpoint token cũng có timeout: Keycloak treo không được làm treo job.
     */
    @Bean
    OAuth2AuthorizedClientManager serviceTokenManager(
            ClientRegistrationRepository registrations,
            OAuth2AuthorizedClientService authorizedClients,
            @Value("${insurbank.service-client.token-timeout:5s}") Duration tokenTimeout) {
        RestClient tokenHttp = RestClient.builder()
                .requestFactory(jdkFactory(tokenTimeout, tokenTimeout))
                .messageConverters(converters -> {
                    converters.clear();
                    converters.add(new FormHttpMessageConverter());
                    converters.add(new OAuth2AccessTokenResponseHttpMessageConverter());
                })
                .defaultStatusHandler(new OAuth2ErrorResponseErrorHandler())
                .build();
        RestClientClientCredentialsTokenResponseClient tokenClient =
                new RestClientClientCredentialsTokenResponseClient();
        tokenClient.setRestClient(tokenHttp);
        ClientCredentialsOAuth2AuthorizedClientProvider provider = new ClientCredentialsOAuth2AuthorizedClientProvider();
        provider.setAccessTokenResponseClient(tokenClient);
        AuthorizedClientServiceOAuth2AuthorizedClientManager manager =
                new AuthorizedClientServiceOAuth2AuthorizedClientManager(registrations, authorizedClients);
        manager.setAuthorizedClientProvider(provider);
        return manager;
    }

    /**
     * Cấu hình chung cho mọi breaker. Mở mạch khi ít nhất 5 trong 10 lời gọi gần nhất lỗi tạm thời: hồ sơ hẹn lại ngay
     * thay vì mỗi hồ sơ chờ hết timeout. Chỉ {@link ExternalServiceUnavailableException} được đếm; 409/422 là câu trả lời
     * nghiệp vụ.
     */
    @Bean
    CircuitBreakerRegistry circuitBreakers(Clock clock) {
        return CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                .minimumNumberOfCalls(5)
                .failureRateThreshold(50)
                .waitDurationInOpenState(Duration.ofSeconds(30))
                .permittedNumberOfCallsInHalfOpenState(2)
                .recordExceptions(ExternalServiceUnavailableException.class)
                .clock(clock)
                .build());
    }

    /** Số liệu {@code resilience4j.circuitbreaker.*{name}} cho mọi breaker trong registry, kể cả breaker tạo sau. */
    @Bean
    MeterBinder circuitBreakerMetrics(CircuitBreakerRegistry breakers) {
        return TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(breakers);
    }

    @Bean
    AiServiceClient aiServiceClient(
            OAuth2AuthorizedClientManager serviceTokenManager,
            OAuth2AuthorizedClientService authorizedClients,
            ClaimAssessmentJson assessments,
            ObjectMapper json,
            CircuitBreakerRegistry breakers,
            @Value("${insurbank.ai.base-url:http://localhost:8083}") String baseUrl,
            @Value("${insurbank.ai.connect-timeout:2s}") Duration connectTimeout,
            @Value("${insurbank.ai.read-timeout:10s}") Duration readTimeout,
            @Value("${insurbank.ai.assess-timeout:120s}") Duration assessTimeout) {
        ClientHttpRequestInterceptor token = tokenInterceptor(serviceTokenManager, authorizedClients);
        // Buffering: AI đòi Content-Length cho multipart (411 nếu upload chunked); ảnh tối đa 5 MB nên đệm được
        RestClient fast = client(baseUrl, new BufferingClientHttpRequestFactory(
                jdkFactory(connectTimeout, readTimeout)), token);
        RestClient slow = client(baseUrl, new BufferingClientHttpRequestFactory(
                jdkFactory(connectTimeout, assessTimeout)), token);
        return new AiServiceClient(fast, slow, breakers.circuitBreaker("ai-service-ocr"),
                breakers.circuitBreaker("ai-service-assess"), assessments, json);
    }

    @Bean
    PaymentBehaviorClient paymentBehaviorClient(
            OAuth2AuthorizedClientManager serviceTokenManager,
            OAuth2AuthorizedClientService authorizedClients,
            ObjectMapper json,
            CircuitBreakerRegistry breakers,
            @Value("${insurbank.payment.base-url:http://localhost:8082}") String baseUrl,
            @Value("${insurbank.payment.connect-timeout:2s}") Duration connectTimeout,
            @Value("${insurbank.payment.read-timeout:5s}") Duration readTimeout) {
        RestClient http = client(baseUrl, jdkFactory(connectTimeout, readTimeout),
                tokenInterceptor(serviceTokenManager, authorizedClients));
        return new PaymentBehaviorClient(http, breakers.circuitBreaker("payment-service"), json);
    }

    /**
     * Token của chính Policy cho mọi request: principal cố định, không lấy từ SecurityContext (request web của người
     * dùng sẽ khiến token bị cache theo từng người). 401/403 từ dịch vụ đích thì bỏ token đã cache để lần sau xin mới.
     */
    private static ClientHttpRequestInterceptor tokenInterceptor(
            OAuth2AuthorizedClientManager manager, OAuth2AuthorizedClientService authorizedClients) {
        Authentication service = new AnonymousAuthenticationToken(
                REGISTRATION_ID, REGISTRATION_ID, AuthorityUtils.createAuthorityList("ROLE_SERVICE"));
        OAuth2ClientHttpRequestInterceptor interceptor = new OAuth2ClientHttpRequestInterceptor(manager);
        interceptor.setClientRegistrationIdResolver(request -> REGISTRATION_ID);
        interceptor.setPrincipalResolver(request -> service);
        interceptor.setAuthorizationFailureHandler(
                OAuth2ClientHttpRequestInterceptor.authorizationFailureHandler(authorizedClients));
        return interceptor;
    }

    private static RestClient client(
            String baseUrl, ClientHttpRequestFactory factory, ClientHttpRequestInterceptor token) {
        return RestClient.builder()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .requestInterceptor(token)
                .requestInterceptor((request, body, execution) -> {
                    // Lần theo một hồ sơ qua Policy → AI/Payment: job đặt claimId vào MDC
                    String correlationId = MDC.get("correlation_id");
                    if (correlationId != null) {
                        request.getHeaders().set("X-Correlation-Id", correlationId);
                    }
                    return execution.execute(request, body);
                })
                .build();
    }

    private static JdkClientHttpRequestFactory jdkFactory(Duration connectTimeout, Duration readTimeout) {
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(readTimeout);
        return factory;
    }

    private static TransactionTemplate writeTx(PlatformTransactionManager txManager) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setTimeout(TX_TIMEOUT_SECONDS);
        return tx;
    }
}
