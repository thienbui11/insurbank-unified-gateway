package com.insurbank.payment.config;

import com.insurbank.payment.adapter.out.bank.MeteredCoreBank;
import com.insurbank.payment.adapter.out.bank.MockCoreBankAdapter;
import com.insurbank.payment.application.port.in.CreateManualPaymentUseCase;
import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
import com.insurbank.payment.application.port.in.GetBehaviorFeaturesQuery;
import com.insurbank.payment.application.port.in.GetDisbursementQuery;
import com.insurbank.payment.application.port.in.GetPaymentQuery;
import com.insurbank.payment.application.port.in.ReconcileDisbursementsUseCase;
import com.insurbank.payment.application.port.in.ReconcilePaymentsUseCase;
import com.insurbank.payment.application.port.in.RetryDisbursementUseCase;
import com.insurbank.payment.application.port.out.AccountActivityPort;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.IdempotencyPort;
import com.insurbank.payment.application.port.out.InboxPort;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.application.service.CreateManualPaymentService;
import com.insurbank.payment.application.service.ExecuteAutoDebitService;
import com.insurbank.payment.application.service.ExecuteDisbursementService;
import com.insurbank.payment.application.service.GetBehaviorFeaturesService;
import com.insurbank.payment.application.service.GetDisbursementService;
import com.insurbank.payment.application.service.GetPaymentService;
import com.insurbank.payment.application.service.ReconcileDisbursementsService;
import com.insurbank.payment.application.service.ReconcilePaymentsService;
import com.insurbank.payment.application.service.ReconciliationSettings;
import com.insurbank.payment.application.service.RetryDisbursementService;
import com.insurbank.payment.infrastructure.id.UuidV7Generator;
import com.insurbank.payment.infrastructure.tracing.Traces;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.task.ThreadPoolTaskSchedulerBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Nơi duy nhất nối use case với adapter. Application service không mang annotation Spring nên đọc và unit test như
 * Java thuần.
 *
 * <p>{@code @EnableScheduling} cho {@code OutboxRelay} (poll bảng outbox theo chu kỳ), {@code PaymentReconciliationJob}
 * và {@code HousekeepingJob}.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
public class PaymentConfig {

    /** Transaction ngắn: quá 5 giây là có vấn đề (khóa, DB chậm), hủy sớm thay vì giữ connection. */
    private static final int TX_TIMEOUT_SECONDS = 5;

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /**
     * Mỗi {@code @Scheduled} một luồng ({@code spring.task.scheduling.pool.size}), để job chậm không giữ chân
     * {@code OutboxRelay}: {@code PaymentReconciliationJob} hỏi ngân hàng tuần tự cho từng lệnh treo.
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

    /**
     * Bean {@link CoreBankPort} duy nhất: adapter đã bọc {@link MeteredCoreBank}. Adapter không tự là bean, nếu không sẽ có
     * hai bean cùng kiểu và chỗ inject có thể nhận nhầm bản không được đo. Adapter ngân hàng thật cũng tạo và bọc ở đây.
     *
     * <p>Profile mặc định cố ý không có bean này: thiếu adapter thật thì ứng dụng không khởi động, thay vì âm thầm dùng
     * ngân hàng giả.
     */
    @Bean
    @Profile({"local", "test"})
    CoreBankPort coreBank(
            JdbcTemplate jdbc,
            PlatformTransactionManager txManager,
            IdGenerator ids,
            Clock clock,
            MeterRegistry meters,
            Traces traces,
            @Value("${insurbank.mock-bank.lost-response-account-refs:}") Set<String> lostResponseAccountRefs) {
        return new MeteredCoreBank(
                new MockCoreBankAdapter(jdbc, txManager, ids, clock, lostResponseAccountRefs), meters, traces);
    }

    @Bean
    ExecuteAutoDebitUseCase executeAutoDebitUseCase(
            PaymentPersistencePort payments,
            OutboxPort outbox,
            InboxPort inbox,
            CoreBankPort coreBank,
            DistributedLockPort locks,
            IdGenerator ids,
            Clock clock,
            PlatformTransactionManager txManager) {
        return new ExecuteAutoDebitService(
                payments, outbox, inbox, coreBank, locks, ids, clock, writeTx(txManager), readTx(txManager));
    }

    /** Chi bồi thường: không có {@link DistributedLockPort}, xem Javadoc của {@link ExecuteDisbursementService}. */
    @Bean
    ExecuteDisbursementUseCase executeDisbursementUseCase(
            DisbursementPersistencePort disbursements,
            InboxPort inbox,
            CoreBankPort coreBank,
            IdGenerator ids,
            Clock clock,
            PlatformTransactionManager txManager) {
        return new ExecuteDisbursementService(
                disbursements, inbox, coreBank, ids, clock, writeTx(txManager), readTx(txManager));
    }

    /** Chi lại do người bấm nên không có inbox: khóa chống trùng là id của lệnh thất bại (ADR-0023). */
    @Bean
    RetryDisbursementUseCase retryDisbursementUseCase(
            DisbursementPersistencePort disbursements,
            CoreBankPort coreBank,
            IdGenerator ids,
            Clock clock,
            PlatformTransactionManager txManager) {
        return new RetryDisbursementService(
                disbursements, coreBank, ids, clock, writeTx(txManager), readTx(txManager));
    }

    /** Cấu hình {@code insurbank.reconciliation.*}, dùng chung cho đối soát payment và đối soát lệnh chi. */
    @Bean
    ReconciliationSettings reconciliationSettings(
            @Value("${insurbank.reconciliation.min-age:2m}") Duration minAge,
            @Value("${insurbank.reconciliation.not-found-grace:5m}") Duration notFoundGrace,
            @Value("${insurbank.reconciliation.batch-size:100}") int batchSize,
            @Value("${insurbank.reconciliation.max-per-run:1000}") int maxPerRun) {
        return new ReconciliationSettings(minAge, notFoundGrace, batchSize, maxPerRun);
    }

    @Bean
    ReconcilePaymentsUseCase reconcilePaymentsUseCase(
            PaymentPersistencePort payments,
            OutboxPort outbox,
            CoreBankPort coreBank,
            DistributedLockPort locks,
            IdGenerator ids,
            Clock clock,
            PlatformTransactionManager txManager,
            ReconciliationSettings settings) {
        return new ReconcilePaymentsService(
                payments, outbox, coreBank, locks, ids, clock, writeTx(txManager), readTx(txManager), settings);
    }

    /** Không cần {@code DistributedLockPort}: luồng chi không dùng Redis lock, optimistic lock đủ cho đối soát. */
    @Bean
    ReconcileDisbursementsUseCase reconcileDisbursementsUseCase(
            DisbursementPersistencePort disbursements,
            CoreBankPort coreBank,
            Clock clock,
            PlatformTransactionManager txManager,
            ReconciliationSettings settings) {
        return new ReconcileDisbursementsService(
                disbursements, coreBank, clock, writeTx(txManager), readTx(txManager), settings);
    }

    @Bean
    CreateManualPaymentUseCase createManualPaymentUseCase(
            PaymentPersistencePort payments,
            OutboxPort outbox,
            IdempotencyPort idempotency,
            CoreBankPort coreBank,
            DistributedLockPort locks,
            IdGenerator ids,
            Clock clock,
            PlatformTransactionManager txManager) {
        return new CreateManualPaymentService(
                payments, outbox, idempotency, coreBank, locks, ids, clock, writeTx(txManager), readTx(txManager));
    }

    @Bean
    GetPaymentQuery getPaymentQuery(PaymentPersistencePort payments, PlatformTransactionManager txManager) {
        return new GetPaymentService(payments, readTx(txManager));
    }

    @Bean
    GetDisbursementQuery getDisbursementQuery(
            DisbursementPersistencePort disbursements, PlatformTransactionManager txManager) {
        return new GetDisbursementService(disbursements, readTx(txManager));
    }

    /** Như {@link CoreBankPort}: profile mặc định chưa có adapter ngân hàng thật nên bean này không tạo được. */
    @Bean
    GetBehaviorFeaturesQuery getBehaviorFeaturesQuery(AccountActivityPort accountActivity) {
        return new GetBehaviorFeaturesService(accountActivity);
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
