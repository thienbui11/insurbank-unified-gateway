package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.in.AutoDebitResult;
import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.support.AbstractPaymentIT;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * Bằng chứng cho ADR-0006 "Redis lock chỉ giảm tranh chấp, không phải đảm bảo đúng đắn".
 *
 * <p>Lock bị thay bằng bản luôn cho qua (như khi Redis mất lock vì failover/GC pause), và 50 sự kiện có event_id KHÁC
 * nhau, lần thu KHÁC nhau cho cùng một kỳ phí: inbox và khóa idempotency đều không chặn được. Chỉ còn partial unique
 * index {@code uq_payment_active_per_installment}, và nó vẫn đủ để chỉ trừ tiền một lần.
 */
class AutoDebitWithoutRedisLockIT extends AbstractPaymentIT {

    @MockitoBean
    private DistributedLockPort locks;

    @Autowired
    private ExecuteAutoDebitUseCase useCase;

    @BeforeEach
    void lockAlwaysGranted() {
        when(locks.callWithLock(any(), any(), any())).thenAnswer(inv -> inv.<Supplier<?>>getArgument(2).get());
    }

    @Test
    @DisplayName("Không có Redis lock, 50 sự kiện khác nhau cho cùng kỳ phí: partial unique index vẫn chỉ cho trừ 1 lần")
    void partialUniqueIndexAloneStopsDoubleChargeWithoutRedisLock() throws Exception {
        String account = openAccount("1000000", "ACTIVE");
        UUID policyId = UUID.randomUUID();
        UUID scheduleId = UUID.randomUUID();

        int threads = 50;
        CountDownLatch start = new CountDownLatch(1);
        List<Future<AutoDebitResult>> futures = new ArrayList<>();
        List<AutoDebitResult> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int i = 0; i < threads; i++) {
                ExecuteAutoDebitCommand command = ExecuteAutoDebitCommand.of(
                        UUID.randomUUID(), policyId, scheduleId, 1, i + 1, "CUS-IT", account, Money.of("250000", "VND"));
                futures.add(pool.submit(() -> {
                    start.await();
                    return useCase.execute(command);
                }));
            }
            start.countDown();
            for (Future<AutoDebitResult> f : futures) {
                results.add(f.get(60, TimeUnit.SECONDS));
            }
        }

        UUID paymentId = results.getFirst().paymentId();
        assertThat(results).allSatisfy(r -> assertThat(r.paymentId()).isEqualTo(paymentId));
        assertThat(results).filteredOn(r -> !r.replayed()).hasSize(1);
        assertThat(count("SELECT count(*) FROM payment.payment WHERE premium_schedule_id = ?", scheduleId))
                .isEqualTo(1);
        assertThat(balanceOf(account)).as("trừ đúng một lần").isEqualByComparingTo("750000");
        assertThat(count(
                        "SELECT count(*) FROM mock_core_bank.ledger_entry le JOIN mock_core_bank.account a"
                                + " ON a.id = le.account_id WHERE a.account_ref = ?",
                        account))
                .isEqualTo(1);
    }
}
