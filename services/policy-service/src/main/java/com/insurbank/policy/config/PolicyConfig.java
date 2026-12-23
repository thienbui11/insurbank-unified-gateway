package com.insurbank.policy.config;

import com.insurbank.policy.application.port.in.ApproveClaimUseCase;
import com.insurbank.policy.application.port.in.LapseOverduePoliciesUseCase;
import com.insurbank.policy.application.port.in.RecordPaymentResultUseCase;
import com.insurbank.policy.application.port.in.ScanDuePremiumsUseCase;
import com.insurbank.policy.application.port.out.ClaimLimitPersistencePort;
import com.insurbank.policy.application.port.out.ClaimPersistencePort;
import com.insurbank.policy.application.port.out.IdGenerator;
import com.insurbank.policy.application.port.out.InboxPort;
import com.insurbank.policy.application.port.out.OutboxPort;
import com.insurbank.policy.application.port.out.PolicyPersistencePort;
import com.insurbank.policy.application.port.out.PremiumSchedulePersistencePort;
import com.insurbank.policy.application.service.ApproveClaimService;
import com.insurbank.policy.application.service.ClaimDecisionCore;
import com.insurbank.policy.application.service.LapseOverduePoliciesService;
import com.insurbank.policy.application.service.RecordPaymentResultService;
import com.insurbank.policy.application.service.ScanDuePremiumsService;
import com.insurbank.policy.domain.model.GracePeriodRule;
import com.insurbank.policy.infrastructure.id.UuidV7Generator;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Nơi duy nhất nối use case với adapter. Application service không mang annotation Spring nên đọc và unit test như
 * Java thuần. {@code @EnableScheduling} cho {@code ClaimSubmissionJob}, {@code DuePremiumJob}, {@code PolicyLapseJob},
 * {@code OutboxRelay}.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class PolicyConfig {

    /** Transaction ngắn: quá 10 giây là có vấn đề (khóa, DB chậm), hủy sớm thay vì giữ connection và khóa dòng. */
    private static final int TX_TIMEOUT_SECONDS = 10;

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * Mỗi {@code @Scheduled} một luồng ({@code spring.task.scheduling.pool.size}), để job chậm không giữ chân
     * {@code OutboxRelay}: {@code ClaimSubmissionJob} chờ AI tới 120 giây mỗi hồ sơ.
     *
     * <p>Thay scheduler mặc định của Spring Boot: khi bật luồng ảo, nó chạy <b>mọi</b> tác vụ {@code fixedDelay} trên
     * một luồng duy nhất. Pool này dùng luồng thường: job ít và cố định nên luồng ảo không có lợi, và relay gọi Kafka
     * client, nơi luồng ảo có thể bị ghim trên Java 21 (xem {@code KafkaConsumerConfig}). Một job vẫn không chạy chồng
     * lên chính nó: lượt sau chỉ được hẹn khi lượt trước xong.
     */
    @Bean
    ThreadPoolTaskScheduler taskScheduler(ThreadPoolTaskSchedulerBuilder builder) {
        return builder.build();
    }

    @Bean
    IdGenerator idGenerator(Clock clock) {
        return new UuidV7Generator(clock);
    }

    @Bean
    GracePeriodRule gracePeriodRule(
            @Value("${insurbank.premium-collection.retry-interval:1d}") Duration retryInterval,
            @Value("${insurbank.premium-collection.max-collect-attempts:5}") int maxCollectAttempts,
            @Value("${insurbank.premium-collection.business-zone:Asia/Ho_Chi_Minh}") ZoneId businessZone) {
        return new GracePeriodRule(retryInterval, maxCollectAttempts, businessZone);
    }

    @Bean
    ScanDuePremiumsUseCase scanDuePremiumsUseCase(
            PremiumSchedulePersistencePort schedules,
            OutboxPort outbox,
            IdGenerator ids,
            Clock clock,
            PlatformTransactionManager txManager,
            @Value("${insurbank.due-premium-job.batch-size:200}") int batchSize,
            @Value("${insurbank.due-premium-job.max-batches-per-run:50}") int maxBatchesPerRun) {
        return new ScanDuePremiumsService(
                schedules, outbox, ids, clock, writeTx(txManager), batchSize, maxBatchesPerRun);
    }

    @Bean
    RecordPaymentResultUseCase recordPaymentResultUseCase(
            PolicyPersistencePort policies,
            PremiumSchedulePersistencePort schedules,
            InboxPort inbox,
            GracePeriodRule rule,
            Clock clock,
            PlatformTransactionManager txManager) {
        return new RecordPaymentResultService(policies, schedules, inbox, rule, clock, writeTx(txManager));
    }

    @Bean
    LapseOverduePoliciesUseCase lapseOverduePoliciesUseCase(
            PolicyPersistencePort policies,
            PremiumSchedulePersistencePort schedules,
            GracePeriodRule rule,
            Clock clock,
            PlatformTransactionManager txManager,
            @Value("${insurbank.lapse-job.batch-size:200}") int batchSize) {
        return new LapseOverduePoliciesService(
                policies, schedules, rule, clock, writeTx(txManager), readTx(txManager), batchSize);
    }

    /** Lõi quyết định tiền của claim, dùng chung cho API duyệt 9a, job hồ sơ nộp qua web và người duyệt. */
    @Bean
    ClaimDecisionCore claimDecisionCore(
            PolicyPersistencePort policies,
            ClaimPersistencePort claims,
            ClaimLimitPersistencePort limits,
            OutboxPort outbox,
            IdGenerator ids,
            Clock clock) {
        return new ClaimDecisionCore(policies, claims, limits, outbox, ids, clock);
    }

    @Bean
    ApproveClaimUseCase approveClaimUseCase(
            ClaimPersistencePort claims, ClaimDecisionCore core, PlatformTransactionManager txManager) {
        return new ApproveClaimService(claims, core, writeTx(txManager));
    }

    private static TransactionTemplate writeTx(PlatformTransactionManager txManager) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setTimeout(TX_TIMEOUT_SECONDS);
        return tx;
    }

    private static TransactionTemplate readTx(PlatformTransactionManager txManager) {
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setReadOnly(true);
        tx.setTimeout(TX_TIMEOUT_SECONDS);
        return tx;
    }
}
