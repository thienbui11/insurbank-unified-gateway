package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
import com.insurbank.payment.application.port.out.IdGenerator;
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
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionOperations;

/** Unit test luồng ADR-0007 với port giả (Mockito), không Spring, không DB. */
class ExecuteAutoDebitServiceTest {

    private static final Instant NOW = Instant.parse("2026-11-15T01:00:00Z");
    private static final UUID PAYMENT_ID = UUID.fromString("0193f000-0000-7000-8000-000000000301");

    private final PaymentPersistencePort payments = mock(PaymentPersistencePort.class);
    private final OutboxPort outbox = mock(OutboxPort.class);
    private final CoreBankPort coreBank = mock(CoreBankPort.class);
    private final AtomicLong idSeq = new AtomicLong(0x301);
    private final IdGenerator ids = () -> new UUID(0x0193f00000007000L, 0x8000000000000000L | idSeq.getAndIncrement());

    private ExecuteAutoDebitService service;
    private ExecuteAutoDebitCommand command;

    @BeforeEach
    void setUp() {
        service = new ExecuteAutoDebitService(
                payments,
                outbox,
                coreBank,
                ids,
                Clock.fixed(NOW, ZoneOffset.UTC),
                TransactionOperations.withoutTransaction(),
                TransactionOperations.withoutTransaction());
        command = ExecuteAutoDebitCommand.of(
                UUID.fromString("0193f000-0000-7000-8000-000000000101"),
                UUID.fromString("0193f000-0000-7000-8000-000000000201"),
                3,
                1,
                "CUS-00187",
                "ACCTKN-00187-01",
                Money.of("1250000", "VND"));

        when(payments.findByIdempotencyKey(any())).thenReturn(Optional.empty());
        // Giả lập DB: insert gán version 0, mỗi update tăng version
        when(payments.insert(any())).thenAnswer(inv -> inv.<Payment>getArgument(0).withVersion(0));
        when(payments.update(any(), any())).thenAnswer(inv -> {
            Payment p = inv.getArgument(0);
            return p.withVersion(p.version() + 1);
        });
    }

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

    @Test
    void replaysExistingPaymentForSameIdempotencyKeyWithoutCallingBank() {
        Payment failedEarlier = Payment.initiate(
                        PAYMENT_ID, command.charge(), PaymentChannel.AUTO_DEBIT, command.idempotencyKey(), NOW)
                .markProcessing(NOW)
                .markFailed("INSUFFICIENT_FUNDS", null, NOW)
                .withVersion(2);
        when(payments.findByIdempotencyKey(command.idempotencyKey())).thenReturn(Optional.of(failedEarlier));

        AutoDebitResult result = service.execute(command);

        assertThat(result.replayed()).isTrue();
        assertThat(result.paymentId()).isEqualTo(PAYMENT_ID);
        assertThat(result.status()).isEqualTo(PaymentStatus.FAILED);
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

    private PaymentEvent captureOutbox() {
        ArgumentCaptor<PaymentEvent> captor = ArgumentCaptor.forClass(PaymentEvent.class);
        verify(outbox).append(captor.capture());
        return captor.getValue();
    }
}
