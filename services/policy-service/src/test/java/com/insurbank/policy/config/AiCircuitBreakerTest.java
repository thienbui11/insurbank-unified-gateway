package com.insurbank.policy.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.insurbank.policy.adapter.out.ai.AiServiceClient;
import com.insurbank.policy.adapter.out.ai.ClaimAssessmentJson;
import com.insurbank.policy.application.port.out.ClaimAssessmentPort.AssessOutcome;
import com.insurbank.policy.application.port.out.ClaimAssessmentPort.AssessRequest;
import com.insurbank.policy.application.port.out.ExternalServiceUnavailableException;
import com.insurbank.policy.application.port.out.InvoiceOcrPort.OcrJobState;
import com.insurbank.policy.domain.model.InvoiceType;
import com.insurbank.policy.support.ServiceStubs;
import com.insurbank.policy.support.ServiceStubs.Reply;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.client.InMemoryOAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;

/**
 * Circuit breaker của client AI, đúng như {@link ClaimSubmissionConfig} nối ở production (lỗi 23/12/2026 nằm ở chỗ nối).
 * AI giả là HTTP server trong tiến trình; đồng hồ chỉnh được nên không phải chờ thật 30 giây mạch mở.
 */
class AiCircuitBreakerTest {

    private static final ServiceStubs STUBS = new ServiceStubs();
    private static final byte[] IMAGE = {1, 2, 3};
    private static final int CALLS_TO_OPEN = 5;
    private static final Duration OPEN_FOR = Duration.ofSeconds(30);

    private final AdjustableClock clock = new AdjustableClock(Instant.parse("2026-12-23T12:00:00Z"));
    private final CountDownLatch aiFinishesAssessment = new CountDownLatch(1);
    private final MeterRegistry meters = new SimpleMeterRegistry();
    private AiServiceClient ai;

    @BeforeEach
    void connect() {
        STUBS.reset();
        ClientRegistration registration = ClientRegistration.withRegistrationId(ClaimSubmissionConfig.REGISTRATION_ID)
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .clientId("policy-service")
                .clientSecret("test-secret")
                .tokenUri(STUBS.baseUrl() + "/token")
                .build();
        InMemoryClientRegistrationRepository registrations = new InMemoryClientRegistrationRepository(registration);
        OAuth2AuthorizedClientService authorizedClients = new InMemoryOAuth2AuthorizedClientService(registrations);
        ObjectMapper json = new ObjectMapper();
        ClaimSubmissionConfig config = new ClaimSubmissionConfig();
        CircuitBreakerRegistry breakers = config.circuitBreakers(clock);
        config.circuitBreakerMetrics(breakers).bindTo(meters);
        ai = config.aiServiceClient(
                config.serviceTokenManager(registrations, authorizedClients, Duration.ofSeconds(5)),
                authorizedClients, new ClaimAssessmentJson(json), json, breakers, STUBS.baseUrl(),
                Duration.ofSeconds(2), Duration.ofSeconds(10), Duration.ofSeconds(60));
    }

    @AfterEach
    void releaseAi() {
        aiFinishesAssessment.countDown();
    }

    @Test
    @DisplayName("AI vừa hoạt động trở lại, một cuộc thẩm định đang chạy lâu: nộp ảnh mới vẫn được nhận")
    void shouldAcceptNewImageWhileLongAssessmentRunsRightAfterAiRecovers() throws Exception {
        STUBS.ocrSubmitFailure = Reply.problem(503, "unavailable");
        for (int i = 0; i < CALLS_TO_OPEN; i++) {
            assertUnavailable(() -> ai.submit(IMAGE, InvoiceType.HOSPITAL));
        }
        assertRejectedWithoutCallingAi(() -> ai.submit(IMAGE, InvoiceType.HOSPITAL));

        STUBS.ocrSubmitFailure = null;
        clock.advance(OPEN_FOR.plusSeconds(1));
        CountDownLatch assessing = new CountDownLatch(1);
        STUBS.duringAssess = () -> {
            assessing.countDown();
            await(aiFinishesAssessment);
        };
        // Job xử lý một hồ sơ: hỏi kết quả OCR rồi thẩm định
        assertThat(ai.state(UUID.randomUUID())).isInstanceOf(OcrJobState.Succeeded.class);
        CompletableFuture<AssessOutcome> assessment = CompletableFuture.supplyAsync(() -> ai.assess(assessRequest()));
        assertThat(assessing.await(10, TimeUnit.SECONDS)).as("AI đang thẩm định").isTrue();

        assertThat(ai.submit(IMAGE, InvoiceType.HOSPITAL)).isNotNull();
        assertThat(ai.submit(IMAGE, InvoiceType.HOSPITAL)).isNotNull();

        assertThat(assessment).as("thẩm định vẫn đang chạy").isNotDone();
        aiFinishesAssessment.countDown();
        assertThat(assessment.get(10, TimeUnit.SECONDS)).isInstanceOf(AssessOutcome.Assessed.class);
    }

    @Test
    @DisplayName("AI sập thật khi thẩm định: sau 5 lần lỗi thì hẹn lại ngay, không gọi AI nữa")
    void shouldFailFastWhenAssessmentKeepsFailing() {
        STUBS.assessDefault = request -> Reply.problem(503, "ai-down");
        for (int i = 0; i < CALLS_TO_OPEN; i++) {
            assertUnavailable(() -> ai.assess(assessRequest()));
        }

        assertRejectedWithoutCallingAi(() -> ai.assess(assessRequest()));
    }

    @Test
    @DisplayName("409 và 422 là câu trả lời nghiệp vụ: không làm mở mạch")
    void shouldNotCountBusinessAnswersAsFailures() {
        STUBS.assessDefault = request -> Reply.problem(409, "claim-ocr-job-not-ready");
        for (int i = 0; i < CALLS_TO_OPEN; i++) {
            assertThat(ai.assess(assessRequest())).isInstanceOf(AssessOutcome.NotReady.class);
        }
        STUBS.assessDefault = request -> Reply.problem(422, "claim-ocr-result-purged");
        for (int i = 0; i < CALLS_TO_OPEN; i++) {
            assertThat(ai.assess(assessRequest())).isInstanceOf(AssessOutcome.Rejected.class);
        }

        STUBS.reset();
        assertThat(ai.assess(assessRequest())).isInstanceOf(AssessOutcome.Assessed.class);
    }

    @Test
    @DisplayName("Số liệu đếm lời gọi bị từ chối theo từng breaker, có mặt bằng 0 từ khi khởi động")
    void shouldCountRejectedCallsPerBreaker() {
        assertThat(rejectedCalls("ai-service-ocr")).isZero();
        STUBS.ocrSubmitFailure = Reply.problem(503, "unavailable");
        for (int i = 0; i < CALLS_TO_OPEN; i++) {
            assertUnavailable(() -> ai.submit(IMAGE, InvoiceType.HOSPITAL));
        }
        assertThat(rejectedCalls("ai-service-ocr")).as("AI lỗi nhưng vẫn được gọi").isZero();

        assertRejectedWithoutCallingAi(() -> ai.submit(IMAGE, InvoiceType.HOSPITAL));

        assertThat(rejectedCalls("ai-service-ocr")).isEqualTo(1);
        assertThat(rejectedCalls("ai-service-assess")).isZero();
    }

    // ------------------------------------------------------------------ hỗ trợ

    private double rejectedCalls(String breaker) {
        return meters.get("resilience4j.circuitbreaker.not.permitted.calls").tag("name", breaker).counter().count();
    }

    private static void assertUnavailable(ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(ExternalServiceUnavailableException.class);
    }

    private static void assertRejectedWithoutCallingAi(ThrowingCallable call) {
        int before = STUBS.requests.size();
        assertUnavailable(call);
        assertThat(STUBS.requests).as("mạch mở: không có request nào tới AI").hasSize(before);
    }

    private static AssessRequest assessRequest() {
        return new AssessRequest("claim:" + UUID.randomUUID(), "CLM-2026-0123456789AB", "SK-2026.1", UUID.randomUUID(),
                OffsetDateTime.parse("2026-01-01T00:00:00+07:00"), null, null, null, null);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class AdjustableClock extends Clock {

        private volatile Instant now;

        AdjustableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
