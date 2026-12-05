package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.in.AutoDebitResult;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankDebitOutcome;
import com.insurbank.payment.application.port.out.CoreBankPort.DebitInstruction;
import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.InboxPort;
import com.insurbank.payment.application.port.out.LockNotAcquiredException;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.domain.event.PaymentEvent;
import com.insurbank.payment.domain.event.PaymentFailed;
import com.insurbank.payment.domain.event.PaymentSucceeded;
import com.insurbank.payment.domain.exception.ActivePaymentAlreadyExistsException;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

/** Unit test luồng ADR-0006/0007 với port giả (Mockito), không Spring, không DB, không Redis. */
class ExecuteAutoDebitServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-15T01:00:00Z");
    private static final UUID PAYMENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000301");
    private static final UUID EVENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000901");
    private static final UUID POLICY_ID = UUID.fromString("0193f000-0000-7000-8000-000000000101");

    private final PaymentPersistencePort payments = mock(PaymentPersistencePort.class);
    private final OutboxPort outbox = mock(OutboxPort.class);
    private final InboxPort inbox = mock(InboxPort.class);
    private final CoreBankPort coreBank = mock(CoreBankPort.class);
    private final RecordingLock locks = new RecordingLock();
    private final RecordingTx tx = new RecordingTx();
    private final AtomicLong idSeq = new AtomicLong(0x301);
    private final IdGenerator ids = () -> new UUID(0x0193f00000007000L, 0x8000000000000000L | idSeq.getAndIncrement());

    private ExecuteAutoDebitService service;
    private ExecuteAutoDebitCommand command;

    @BeforeEach
    void setUp() {
        service = new ExecuteAutoDebitService(
                payments,
                outbox,
                inbox,
                coreBank,
                locks,
                ids,
                Clock.fixed(NOW, ZoneOffset.UTC),
                tx,
                TransactionOperations.withoutTransaction());
        command = ExecuteAutoDebitCommand.of(
                EVENT_ID,
                POLICY_ID,
                UUID.fromString("0193f000-0000-7000-8000-000000000201"),
                3,
                1,
                "CUS-00187",
                "ACCTKN-00187-01",
                Money.of("1250000", "VND"));

        when(inbox.markProcessed(any())).thenReturn(true);
        when(payments.findByIdempotencyKey(any())).thenReturn(Optional.empty());
        // Giả lập DB: insert gán version 0, mỗi update tăng version
        when(payments.insert(any())).thenAnswer(inv -> inv.<Payment>getArgument(0).withVersion(0));
        when(payments.update(any(), any())).thenAnswer(inv -> {
            Payment p = inv.getArgument(0);
            return p.withVersion(p.version() + 1);
        });
    }

    // ------------------------------------------------------------------ kết quả ngân hàng

    @Test
    void approvedDebitSucceedsAndWritesPaymentSucceededToOutbox() {
        when(coreBank.debit(any())).thenReturn(new BankDebitOutcome.Approved("MCB-0001"));

        AutoDebitResult result = service.execute(command);

        assertThat(result.status()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(result.bankReference()).isEqualTo("MCB-0001");
        assertThat(result.replayed()).isFalse();

        ArgumentCaptor<DebitInstruction> sent = ArgumentCaptor.forClass(DebitInstruction.class);
        verify(coreBank).debit(sent.capture());
        assertThat(sent.getValue().externalRef()).as("external_ref = payment.id").isEqualTo(result.paymentId());
        assertThat(sent.getValue().amount()).isEqualTo(Money.of("1250000", "VND"));
        assertThat(sent.getValue().expiresAt())
                .as("lệnh có hạn hiệu lực để job đối soát kết luận được 'ngân hàng không có lệnh' (ADR-0012)")
                .isEqualTo(NOW.plus(Payment.DEBIT_INSTRUCTION_VALIDITY));

        verify(payments).update(any(), eq(PaymentStatus.PENDING));
        verify(payments).update(any(), eq(PaymentStatus.PROCESSING));
        PaymentEvent event = captureOutbox();
        assertThat(event).isInstanceOf(PaymentSucceeded.class);
        assertThat(event.paymentId()).isEqualTo(result.paymentId());
        assertThat(event.eventId()).isNotEqualTo(result.paymentId());
    }

    @Test
    void declinedDebitFailsAndWritesPaymentFailedWithRetryableFlag() {
        when(coreBank.debit(any())).thenReturn(new BankDebitOutcome.Declined("INSUFFICIENT_FUNDS", "Không đủ", true));

        AutoDebitResult result = service.execute(command);

        assertThat(result.status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(result.failureCode()).isEqualTo("INSUFFICIENT_FUNDS");
        PaymentEvent event = captureOutbox();
        assertThat(event).isInstanceOfSatisfying(PaymentFailed.class, f -> assertThat(f.retryable()).isTrue());
    }

    @Test
    void bankExceptionMeansUnknownWithoutRetryAndWithoutEvent() {
        when(coreBank.debit(any())).thenThrow(new RuntimeException("Read timed out"));

        AutoDebitResult result = service.execute(command);

        assertThat(result.status()).isEqualTo(PaymentStatus.UNKNOWN);
        verify(coreBank).debit(any()); // đúng một lần: không retry lệnh trừ tiền
        verify(outbox, never()).append(any());
    }

    @Test
    void unknownOutcomeFromAdapterIsRecordedAsUnknown() {
        when(coreBank.debit(any())).thenReturn(new BankDebitOutcome.Unknown("Hết thời gian chờ"));

        assertThat(service.execute(command).status()).isEqualTo(PaymentStatus.UNKNOWN);
        verify(outbox, never()).append(any());
    }

    // ------------------------------------------------------------------ idempotency

    @Test
    void replaysExistingPaymentForSameIdempotencyKeyWithoutLockOrBankCall() {
        when(payments.findByIdempotencyKey(command.idempotencyKey())).thenReturn(Optional.of(failedEarlier()));

        AutoDebitResult result = service.execute(command);

        assertThat(result.replayed()).isTrue();
        assertThat(result.paymentId()).isEqualTo(PAYMENT_ID);
        assertThat(result.status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(locks.keys).as("bước 0 trả lời được thì không cần lock").isEmpty();
        verify(payments, never()).insert(any());
        verify(coreBank, never()).debit(any());
    }

    @Test
    void returnsActivePaymentWhenUniqueIndexRejectsInsert() {
        Payment activeFromOtherThread = Payment.initiate(
                        PAYMENT_ID, command.charge(), PaymentChannel.AUTO_DEBIT, command.idempotencyKey(), NOW)
                .markProcessing(NOW)
                .withVersion(1);
        doThrow(new ActivePaymentAlreadyExistsException(command.premiumScheduleId(), null))
                .when(payments)
                .insert(any());
        when(payments.findActiveByPremiumScheduleId(command.premiumScheduleId()))
                .thenReturn(Optional.of(activeFromOtherThread));

        AutoDebitResult result = service.execute(command);

        assertThat(result.replayed()).isTrue();
        assertThat(result.paymentId()).isEqualTo(PAYMENT_ID);
        assertThat(result.status()).isEqualTo(PaymentStatus.PROCESSING);
        verify(coreBank, never()).debit(any());
        verify(outbox, never()).append(any());
    }

    @Test
    void idempotencyKeyCombinesScheduleAndAttempt() {
        assertThat(command.idempotencyKey()).isEqualTo("autodebit:0193f000-0000-7000-8000-000000000201:1");
    }

    // ------------------------------------------------------------------ inbox

    @Test
    @DisplayName("Inbox được ghi trong CÙNG transaction với INSERT payment (TX1), không phải transaction riêng")
    void inboxIsWrittenInSameTransactionAsPaymentInsert() {
        AtomicInteger inboxTx = new AtomicInteger();
        AtomicInteger insertTx = new AtomicInteger();
        when(inbox.markProcessed(EVENT_ID)).thenAnswer(inv -> {
            inboxTx.set(tx.current);
            return true;
        });
        doAnswer(inv -> {
                    insertTx.set(tx.current);
                    return inv.<Payment>getArgument(0).withVersion(0);
                })
                .when(payments)
                .insert(any());
        when(coreBank.debit(any())).thenReturn(new BankDebitOutcome.Approved("MCB-0001"));

        service.execute(command);

        assertThat(inboxTx.get()).as("inbox nằm trong một transaction").isPositive();
        assertThat(inboxTx.get()).isEqualTo(insertTx.get());
        assertThat(tx.count).as("TX1 + TX2").isEqualTo(2);
    }

    @Test
    @DisplayName("Sự kiện giao lặp vượt qua bước 0 (chạy song song) bị inbox chặn ở TX1: trả payment cũ, không gọi ngân hàng")
    void duplicateEventCaughtByInboxReplaysWithoutCallingBank() {
        Payment processingElsewhere = Payment.initiate(
                        PAYMENT_ID, command.charge(), PaymentChannel.AUTO_DEBIT, command.idempotencyKey(), NOW)
                .markProcessing(NOW)
                .withVersion(1);
        when(inbox.markProcessed(EVENT_ID)).thenReturn(false);
        // Bước 0 chưa thấy, tới TX1 (sau khi luồng kia commit) thì thấy
        when(payments.findByIdempotencyKey(command.idempotencyKey()))
                .thenReturn(Optional.empty(), Optional.of(processingElsewhere));

        AutoDebitResult result = service.execute(command);

        assertThat(result.replayed()).isTrue();
        assertThat(result.paymentId()).isEqualTo(PAYMENT_ID);
        verify(payments, never()).insert(any());
        verify(coreBank, never()).debit(any());
        verify(outbox, never()).append(any());
    }

    @Test
    void inboxEntryWithoutPaymentIsReportedAsCorruptData() {
        when(inbox.markProcessed(EVENT_ID)).thenReturn(false);

        assertThatThrownBy(() -> service.execute(command)).isInstanceOf(IllegalStateException.class);
        verify(payments, never()).insert(any());
        verify(coreBank, never()).debit(any());
    }

    // ------------------------------------------------------------------ Redis lock

    @Test
    @DisplayName("TX1, gọi ngân hàng và TX2 đều chạy khi đang giữ lock:policy:{policyId}, chờ tối đa 2 s")
    void collectsWhileHoldingPolicyLock() {
        AtomicInteger bankCalledWithLockDepth = new AtomicInteger(-1);
        when(coreBank.debit(any())).thenAnswer(inv -> {
            bankCalledWithLockDepth.set(locks.depth);
            return new BankDebitOutcome.Approved("MCB-0001");
        });

        service.execute(command);

        assertThat(locks.keys).containsExactly("lock:policy:" + POLICY_ID);
        assertThat(locks.waits).containsExactly(Duration.ofSeconds(2));
        assertThat(bankCalledWithLockDepth.get()).as("ngân hàng được gọi bên trong lock").isEqualTo(1);
        assertThat(locks.depth).as("đã nhả lock").isZero();
    }

    @Test
    @DisplayName("Lock bận: ném LockNotAcquiredException, chưa ghi inbox/payment, chưa gọi ngân hàng")
    void busyLockDoesNothingAndLetsCallerRetry() {
        locks.busy = true;

        assertThatThrownBy(() -> service.execute(command)).isInstanceOf(LockNotAcquiredException.class);

        verify(inbox, never()).markProcessed(any());
        verify(payments, never()).insert(any());
        verify(coreBank, never()).debit(any());
        assertThat(tx.count).isZero();
    }

    @Test
    @DisplayName("Redis sập: fail-closed, lỗi nổi lên để Kafka giao lại; không thu tiền khi thiếu một lớp bảo vệ")
    void redisDownFailsClosedWithoutTouchingMoney() {
        locks.down = true;

        assertThatThrownBy(() -> service.execute(command))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Redis");

        verify(inbox, never()).markProcessed(any());
        verify(payments, never()).insert(any());
        verify(coreBank, never()).debit(any());
        assertThat(tx.count).isZero();
    }

    // ------------------------------------------------------------------ helpers

    private Payment failedEarlier() {
        return Payment.initiate(PAYMENT_ID, command.charge(), PaymentChannel.AUTO_DEBIT, command.idempotencyKey(), NOW)
                .markProcessing(NOW)
                .markFailed("INSUFFICIENT_FUNDS", null, NOW)
                .withVersion(2);
    }

    private PaymentEvent captureOutbox() {
        ArgumentCaptor<PaymentEvent> captor = ArgumentCaptor.forClass(PaymentEvent.class);
        verify(outbox).append(captor.capture());
        return captor.getValue();
    }

    /** Lock giả: ghi lại key, thời gian chờ và độ sâu (đang ở trong lock hay không). */
    private static final class RecordingLock implements DistributedLockPort {
        final List<String> keys = new ArrayList<>();
        final List<Duration> waits = new ArrayList<>();
        int depth;
        boolean busy;
        /** Giả lập Redis không kết nối được: adapter thật để lỗi Redisson nổi lên (ADR-0011, fail-closed). */
        boolean down;

        @Override
        public <T> T callWithLock(String key, Duration waitTime, Supplier<T> action) {
            keys.add(key);
            waits.add(waitTime);
            if (down) {
                throw new IllegalStateException("Redis connection refused");
            }
            if (busy) {
                throw new LockNotAcquiredException(key, waitTime);
            }
            depth++;
            try {
                return action.get();
            } finally {
                depth--;
            }
        }
    }

    /** Transaction giả: đánh số từng transaction để kiểm tra hai thao tác có chung một transaction không. */
    private static final class RecordingTx implements TransactionOperations {
        int count;
        int current;

        @Override
        public <T> T execute(TransactionCallback<T> action) {
            current = ++count;
            try {
                return action.doInTransaction(new SimpleTransactionStatus());
            } finally {
                current = 0;
            }
        }
    }
}
