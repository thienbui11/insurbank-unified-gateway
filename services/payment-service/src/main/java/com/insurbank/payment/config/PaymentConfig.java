package com.insurbank.payment.config;

import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.InboxPort;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.application.service.ExecuteAutoDebitService;
import com.insurbank.payment.infrastructure.id.UuidV7Generator;
import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Nơi duy nhất nối use case với adapter. Application service không mang annotation Spring nên đọc và unit test như
 * Java thuần.
 *
 * <p>{@code @EnableScheduling} cho {@code OutboxRelay} (poll bảng outbox theo chu kỳ).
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

    @Bean
    IdGenerator idGenerator(Clock clock) {
        return new UuidV7Generator(clock);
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
        TransactionTemplate tx = new TransactionTemplate(txManager);
        tx.setTimeout(TX_TIMEOUT_SECONDS);
        TransactionTemplate readTx = new TransactionTemplate(txManager);
        readTx.setReadOnly(true);
        readTx.setTimeout(TX_TIMEOUT_SECONDS);
        return new ExecuteAutoDebitService(payments, outbox, inbox, coreBank, locks, ids, clock, tx, readTx);
    }
}
