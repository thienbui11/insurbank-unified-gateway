package com.insurbank.payment.adapter.in.scheduling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.domain.event.PaymentSucceeded;
import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.domain.model.PaymentStatus;
import com.insurbank.payment.support.AbstractKafkaIT;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Các job chạy bằng scheduler thật của ứng dụng, chu kỳ rút xuống 200 ms, trong lúc {@code PaymentReconciliationJob}
 * đang chờ ngân hàng trả lời. Ngân hàng chậm không được giữ chân {@code OutboxRelay}.
 *
 * <p>{@code @DirtiesContext}: context này có job tự chạy, không được sống tiếp cùng các IT khác trên chung một DB.
 */
@TestPropertySource(properties = {
    "insurbank.outbox.relay.initial-delay-ms=200",
    "insurbank.outbox.relay.poll-interval-ms=200",
    "insurbank.reconciliation.enabled=true",
    "insurbank.reconciliation.initial-delay-ms=200",
    "insurbank.reconciliation.interval-ms=200"
})
@DirtiesContext
class SlowJobIsolationIT extends AbstractKafkaIT {

    /** Lâu hơn mọi bước chờ của test: ngân hàng chỉ trả lời khi test cho phép. */
    private static final Duration BANK_HANGS = Duration.ofSeconds(60);
    private static final Duration A_FEW_SECONDS = Duration.ofSeconds(5);

    @Autowired
    private SlowInquiryBank bank;

    @Autowired
    private OutboxPort outbox;

    @Autowired
    private PaymentPersistencePort payments;

    @Autowired
    private IdGenerator ids;

    @Autowired
    private TransactionTemplate tx;

    @Autowired
    private ApplicationContext context;

    @BeforeEach
    void reconciliationJobIsWaitingForBank() throws InterruptedException {
        bank.hang();
        stuckProcessing();
        assertThat(bank.awaitCall(Duration.ofSeconds(20))).as("job đã hỏi ngân hàng và đang chờ").isTrue();
    }

    @AfterEach
    void releaseBank() {
        bank.answer();
    }

    @Test
    @DisplayName("Ngân hàng chậm: sự kiện trong outbox vẫn lên Kafka trong vài giây")
    void shouldRelayOutboxWhileReconciliationIsWaitingForBank() {
        UUID eventId = UUID.randomUUID();
        tx.executeWithoutResult(s -> outbox.append(succeeded(eventId)));

        await("PaymentSucceeded được gửi").atMost(A_FEW_SECONDS).untilAsserted(() -> assertThat(jdbc.queryForObject(
                        "SELECT status FROM payment.outbox_event WHERE id = ?", String.class, eventId))
                .isEqualTo("SENT"));
        assertThat(bank.inFlight).as("ngân hàng vẫn chưa trả lời").hasValue(1);
    }

    @Test
    @DisplayName("Lượt trước chưa xong thì job không chạy chồng lên chính nó")
    void shouldNotOverlapWithItself() {
        stuckProcessing();

        // 2 giây = 10 chu kỳ của job
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(4))
                .untilAsserted(() -> assertThat(bank.maxInFlight).hasValue(1));
    }

    @Test
    @DisplayName("Pool của job không thay executor chung: @Async hay MVC async sau này không chiếm luồng của job")
    void shouldKeepVirtualThreadApplicationExecutor() throws Exception {
        AsyncTaskExecutor executor = context.getBean("applicationTaskExecutor", AsyncTaskExecutor.class);

        assertThat(executor.submit(() -> Thread.currentThread().isVirtual()).get()).isTrue();
    }

    // ------------------------------------------------------------------ hỗ trợ

    /** Payment PROCESSING tạo 10 phút trước, chưa từng gửi ngân hàng (pod chết ngay sau TX1). */
    private void stuckProcessing() {
        Instant at = Instant.now().minus(Duration.ofMinutes(10));
        Payment pending = Payment.initiate(
                ids.newId(), charge(), PaymentChannel.AUTO_DEBIT, "autodebit:" + UUID.randomUUID() + ":1", at);
        tx.executeWithoutResult(s -> payments.update(payments.insert(pending).markProcessing(at), PaymentStatus.PENDING));
    }

    private static PaymentSucceeded succeeded(UUID eventId) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        return new PaymentSucceeded(
                eventId, now, UUID.randomUUID(), charge(), PaymentChannel.AUTO_DEBIT, "MCB-IT", now);
    }

    private static InstallmentCharge charge() {
        return new InstallmentCharge(
                UUID.randomUUID(), UUID.randomUUID(), 1, "CUS-IT", "ACCTKN-IT-SLOW", Money.of("250000", "VND"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class SlowBankConfig {

        @Bean
        @Primary
        SlowInquiryBank slowInquiryBank(@Qualifier("mockCoreBankAdapter") CoreBankPort bank) {
            return new SlowInquiryBank(bank);
        }
    }

    /**
     * Ngân hàng giả lập thật, chỉ chậm ở câu hỏi trạng thái lệnh trích nợ. Không dùng spy của Mockito: job gọi bean này
     * từ luồng khác trong lúc test đang cài hành vi, việc Mockito không hỗ trợ.
     */
    static class SlowInquiryBank implements CoreBankPort {

        private final CoreBankPort delegate;
        final AtomicInteger inFlight = new AtomicInteger();
        final AtomicInteger maxInFlight = new AtomicInteger();
        /** Một tham chiếu cho cả hai chốt: job đang chạy không bao giờ thấy chốt mới lẫn với chốt cũ. */
        private volatile Gate gate = Gate.open();

        SlowInquiryBank(CoreBankPort delegate) {
            this.delegate = delegate;
        }

        void hang() {
            maxInFlight.set(0);
            gate = Gate.closed();
        }

        boolean awaitCall(Duration timeout) throws InterruptedException {
            return gate.called().await(timeout.toSeconds(), TimeUnit.SECONDS);
        }

        void answer() {
            gate.answers().countDown();
        }

        @Override
        public DebitInquiry inquire(UUID externalRef) {
            Gate current = gate;
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                current.called().countDown();
                current.answers().await(BANK_HANGS.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                inFlight.decrementAndGet();
            }
            return delegate.inquire(externalRef);
        }

        @Override
        public BankDebitOutcome debit(DebitInstruction instruction) {
            return delegate.debit(instruction);
        }

        @Override
        public BankCreditOutcome credit(CreditInstruction instruction) {
            return delegate.credit(instruction);
        }

        @Override
        public CreditInquiry inquireCredit(UUID externalRef) {
            return delegate.inquireCredit(externalRef);
        }

        private record Gate(CountDownLatch called, CountDownLatch answers) {

            static Gate closed() {
                return new Gate(new CountDownLatch(1), new CountDownLatch(1));
            }

            static Gate open() {
                return new Gate(new CountDownLatch(0), new CountDownLatch(0));
            }
        }
    }
}
