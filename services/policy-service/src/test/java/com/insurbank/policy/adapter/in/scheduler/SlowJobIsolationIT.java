package com.insurbank.policy.adapter.in.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.insurbank.policy.application.command.SubmitClaimCommand;
import com.insurbank.policy.application.port.in.ScanDuePremiumsUseCase;
import com.insurbank.policy.application.port.in.SubmitClaimResult;
import com.insurbank.policy.application.port.in.SubmitClaimUseCase;
import com.insurbank.policy.domain.model.Benefit;
import com.insurbank.policy.domain.model.RequestKey;
import com.insurbank.policy.support.AbstractKafkaIT;
import com.insurbank.policy.support.ServiceStubs;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

/**
 * Các job chạy bằng scheduler thật của ứng dụng, chu kỳ rút xuống 200 ms, trong lúc {@code ClaimSubmissionJob} đang
 * chờ AI trả lời (tối đa 120 giây mỗi hồ sơ ở production). AI không được giữ chân job khác.
 *
 * <p>{@code @DirtiesContext}: context này có job tự chạy, không được sống tiếp cùng các IT khác trên chung một DB.
 */
@TestPropertySource(properties = {
    "insurbank.outbox.relay.initial-delay-ms=200",
    "insurbank.outbox.relay.poll-interval-ms=200",
    "insurbank.due-premium-job.enabled=true",
    "insurbank.due-premium-job.initial-delay-ms=200",
    "insurbank.due-premium-job.interval-ms=200",
    "insurbank.claim-submission.enabled=true",
    "insurbank.claim-submission.initial-delay-ms=200",
    "insurbank.claim-submission.poll-interval-ms=200"
})
@DirtiesContext
class SlowJobIsolationIT extends AbstractKafkaIT {

    private static final ServiceStubs STUBS = new ServiceStubs();
    private static final LocalDate TODAY = LocalDate.now(ZoneId.of("Asia/Ho_Chi_Minh"));
    /** Lâu hơn mọi bước chờ của test: AI chỉ trả lời khi test cho phép. */
    private static final Duration AI_HANGS = Duration.ofSeconds(60);
    private static final Duration A_FEW_SECONDS = Duration.ofSeconds(5);

    @DynamicPropertySource
    static void stubProperties(DynamicPropertyRegistry registry) {
        registry.add("insurbank.ai.base-url", STUBS::baseUrl);
        registry.add("insurbank.payment.base-url", STUBS::baseUrl);
        registry.add("spring.security.oauth2.client.provider.insurbank.token-uri", () -> STUBS.baseUrl() + "/token");
        registry.add("spring.security.oauth2.client.registration.policy-service.client-secret", () -> "it-secret");
    }

    @Autowired
    private SubmitClaimUseCase submitClaim;

    @Autowired
    private ScanDuePremiumsUseCase scanDuePremiums;

    @Autowired
    private ApplicationContext context;

    private final CountDownLatch aiAnswers = new CountDownLatch(1);
    private final AtomicInteger assessmentsInFlight = new AtomicInteger();
    private final AtomicInteger maxAssessmentsInFlight = new AtomicInteger();

    @BeforeEach
    void claimSubmissionJobIsWaitingForAi() throws InterruptedException {
        STUBS.reset();
        CountDownLatch aiCalled = new CountDownLatch(1);
        STUBS.duringAssess = () -> {
            maxAssessmentsInFlight.accumulateAndGet(assessmentsInFlight.incrementAndGet(), Math::max);
            aiCalled.countDown();
            awaitAnswer();
            assessmentsInFlight.decrementAndGet();
        };
        submitClaim();
        assertThat(aiCalled.await(20, TimeUnit.SECONDS)).as("job đã gọi AI và đang chờ").isTrue();
    }

    @AfterEach
    void releaseAi() {
        aiAnswers.countDown();
    }

    @Test
    @DisplayName("AI chậm: sự kiện trong outbox vẫn lên Kafka trong vài giây")
    void shouldRelayOutboxWhileClaimAssessmentIsWaitingForAi() {
        UUID schedule = dueInstallment();
        scanDuePremiums.publishDuePremiums();

        await("PremiumDue được gửi").atMost(A_FEW_SECONDS)
                .untilAsserted(() -> assertThat(premiumDueOutboxStatus(schedule)).containsExactly("SENT"));
        assertThat(assessmentsInFlight).as("AI vẫn chưa trả lời").hasValue(1);
    }

    @Test
    @DisplayName("AI chậm: DuePremiumJob vẫn quét kỳ đến hạn")
    void shouldScanDuePremiumsWhileClaimAssessmentIsWaitingForAi() {
        UUID schedule = dueInstallment();

        await("DuePremiumJob nhận kỳ phí").atMost(A_FEW_SECONDS)
                .untilAsserted(() -> assertThat(scheduleStatus(schedule)).isEqualTo("COLLECTING"));
        assertThat(assessmentsInFlight).as("AI vẫn chưa trả lời").hasValue(1);
    }

    @Test
    @DisplayName("Lượt trước chưa xong thì job không chạy chồng lên chính nó, dù còn hồ sơ chờ")
    void shouldNotOverlapWithItself() {
        submitClaim();

        // 2 giây = 10 chu kỳ của job
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(4))
                .untilAsserted(() -> assertThat(maxAssessmentsInFlight).hasValue(1));
    }

    @Test
    @DisplayName("Pool của job không thay executor chung: @Async hay MVC async sau này không chiếm luồng của job")
    void shouldKeepVirtualThreadApplicationExecutor() throws Exception {
        AsyncTaskExecutor executor = context.getBean("applicationTaskExecutor", AsyncTaskExecutor.class);

        assertThat(executor.submit(() -> Thread.currentThread().isVirtual()).get()).isTrue();
    }

    // ------------------------------------------------------------------ hỗ trợ

    private void awaitAnswer() {
        try {
            aiAnswers.await(AI_HANGS.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void submitClaim() {
        UUID policy = insertPolicy("ACTIVE", 30);
        insertHealthBenefitLimits();
        jdbc.update("UPDATE policy.product SET rules_version = 'SK-2026.1' WHERE code = 'HEALTH_IT'");
        SubmitClaimResult result = submitClaim.submit(new SubmitClaimCommand(
                policy, Benefit.INPATIENT, LocalDate.of(2026, 11, 2), null, new byte[] {1, 2, 3}, "u-officer-01",
                new RequestKey("insurbank-web", "idem-" + UUID.randomUUID(), "a".repeat(64))));
        assertThat(result).isInstanceOf(SubmitClaimResult.Accepted.class);
    }

    private UUID dueInstallment() {
        return insertSchedule(insertPolicy("ACTIVE", 30), 1, TODAY, "SCHEDULED", 0, Instant.now().minusSeconds(60));
    }

    private List<String> premiumDueOutboxStatus(UUID schedule) {
        return jdbc.queryForList(
                "SELECT status FROM policy.outbox_event"
                        + " WHERE event_type = 'PremiumDue' AND payload ->> 'premiumScheduleId' = ?",
                String.class,
                schedule.toString());
    }
}
