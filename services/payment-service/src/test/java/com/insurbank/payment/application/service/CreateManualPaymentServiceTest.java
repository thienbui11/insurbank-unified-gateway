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

import com.insurbank.payment.application.command.CreateManualPaymentCommand;
import com.insurbank.payment.application.port.in.ManualPaymentResult;
import com.insurbank.payment.application.port.in.PaymentView;
import com.insurbank.payment.application.port.in.Rejection;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.BankDebitOutcome;
import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.IdempotencyPort;
import com.insurbank.payment.application.port.out.LockNotAcquiredException;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.domain.event.PaymentSucceeded;
import com.insurbank.payment.domain.exception.ActivePaymentAlreadyExistsException;
import com.insurbank.payment.domain.model.InstallmentCharge;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

/** Unit test POST /v1/payments ở mức use case (ADR-0006, 0007, 0013), port giả, không Spring. */
class CreateManualPaymentServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-04T03:00:00Z");
    private static final UUID SCHEDULE_ID = UUID.fromString("0193f000-0000-7000-8000-000000000201");
    private static final Money PREMIUM = Money.of("1250000", "VND");

    private final PaymentPersistencePort payments = mock(PaymentPersistencePort.class);
    private final OutboxPort outbox = mock(OutboxPort.class);
    private final CoreBankPort coreBank = mock(CoreBankPort.class);
    private final FakeIdempotency idempotency = new FakeIdempotency();
    private final FakeLock locks = new FakeLock();
    private final RecordingTx tx = new RecordingTx();
    private final AtomicLong idSeq = new AtomicLong(0x500);
    private final IdGenerator ids = () -> new UUID(0x0193f00000007000L, 0x8000000000000000L | idSeq.getAndIncrement());

    private CreateManualPaymentService service;
    private CreateManualPaymentCommand command;

    @BeforeEach
    void setUp() {
        service = new CreateManualPaymentService(
                payments,
                outbox,
                idempotency,
                coreBank,
                locks,
                ids,
                Clock.fixed(NOW, ZoneOffset.UTC),
                tx,
                TransactionOperations.withoutTransaction());
        command = new CreateManualPaymentCommand("teller-app", "idem-key-0001", "a".repeat(64), SCHEDULE_ID, PREMIUM);

        when(payments.findByIdempotencyKey(any())).thenReturn(Optional.empty());
        when(payments.insert(any())).thenAnswer(inv -> inv.<Payment>getArgument(0).withVersion(0));
        // Giả lập DB: mỗi update tăng version. Stub riêng cho PROCESSING → kết quả (TX2) đặt SAU stub chung để được ưu tiên
        doAnswer(inv -> {
                    Payment p = inv.getArgument(0);
                    return p.withVersion(p.version() + 1);
                })
                .when(payments)
                .update(any(), any());
        doAnswer(inv -> {
                    tx.txOfLastUpdateFromProcessing = tx.current;
                    Payment p = inv.getArgument(0);
                    return p.withVersion(p.version() + 1);
                })
                .when(payments)
                .update(any(), eq(PaymentStatus.PROCESSING));
    }

    // ------------------------------------------------------------------ luồng chính

    @Test
    @DisplayName("Kỳ đã FAILED: thu lại bằng dữ liệu kỳ của lần trước, kênh MANUAL_API; COMPLETED cùng commit với kết quả")
    void recollectsFailedInstallmentAndCompletesKeyInSameCommitAsResult() {
        Payment failed = failedAutoDebit();
        when(payments.findLatestByPremiumScheduleId(SCHEDULE_ID)).thenReturn(Optional.of(failed));
        when(coreBank.debit(any())).thenReturn(new BankDebitOutcome.Approved("MCB-0099"));

        ManualPaymentResult result = service.create(command);

        assertThat(result).isInstanceOfSatisfying(ManualPaymentResult.Completed.class, c -> {
            assertThat(c.payment().status()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(c.payment().channel()).isEqualTo(PaymentChannel.MANUAL_API);
            assertThat(c.responseStatus()).isEqualTo(201);
            assertThat(c.replayed()).isFalse();
        });
        ArgumentCaptor<Payment> inserted = ArgumentCaptor.forClass(Payment.class);
        verify(payments).insert(inserted.capture());
        assertThat(inserted.getValue().charge())
                .as("tài khoản trích nợ lấy từ lần thu trước, không từ client")
                .isEqualTo(failed.charge());
        assertThat(inserted.getValue().idempotencyKey()).isEqualTo(command.paymentIdempotencyKey());

        assertThat(idempotency.completed).hasSize(1);
        assertThat(idempotency.completed.getFirst().status()).isEqualTo(201);
        assertThat(idempotency.completedInTx.getFirst())
                .as("idempotency COMPLETED và kết quả trừ tiền cùng một transaction (TX2)")
                .isEqualTo(tx.txOfLastUpdateFromProcessing);
        verify(outbox).append(any(PaymentSucceeded.class));
        assertThat(locks.keys).containsExactly("lock:policy:" + failed.policyId());
    }

    @Test
    @DisplayName("Ngân hàng timeout: 202 UNKNOWN được lưu, không phát sự kiện")
    void bankTimeoutReturnsAcceptedAndStoresIt() {
        when(payments.findLatestByPremiumScheduleId(SCHEDULE_ID)).thenReturn(Optional.of(failedAutoDebit()));
        when(coreBank.debit(any())).thenThrow(new IllegalStateException("read timed out"));

        ManualPaymentResult result = service.create(command);

        assertThat(result).isInstanceOfSatisfying(ManualPaymentResult.Completed.class, c -> {
            assertThat(c.payment().status()).isEqualTo(PaymentStatus.UNKNOWN);
            assertThat(c.responseStatus()).isEqualTo(202);
        });
        assertThat(idempotency.completed.getFirst().status()).isEqualTo(202);
        verify(outbox, never()).append(any());
    }

    // ------------------------------------------------------------------ idempotency (ADR-0006)

    @Test
    void completedKeyReplaysStoredResponseWithoutTouchingPayments() {
        PaymentView stored = PaymentView.of(failedAutoDebit());
        idempotency.next = new IdempotencyPort.Claim.Replay(IdempotencyPort.StoredResponse.of(stored, 201));

        ManualPaymentResult result = service.create(command);

        assertThat(result).isEqualTo(new ManualPaymentResult.Completed(stored, true));
        verify(payments, never()).findLatestByPremiumScheduleId(any());
        verify(coreBank, never()).debit(any());
    }

    @Test
    void storedRejectionIsReplayedToo() {
        idempotency.next = new IdempotencyPort.Claim.Replay(
                IdempotencyPort.StoredResponse.of(Rejection.AMOUNT_MISMATCH, "Số tiền phải đúng"));

        assertThat(service.create(command))
                .isEqualTo(new ManualPaymentResult.Rejected(Rejection.AMOUNT_MISMATCH, "Số tiền phải đúng", true));
    }

    @Test
    @DisplayName("Request cùng khóa đang chạy: 409 + Retry-After theo lease còn lại, không làm gì")
    void keyInProgressReturnsBusyWithRemainingLease() {
        idempotency.next = new IdempotencyPort.Claim.InProgress(NOW.plusSeconds(17));

        assertThat(service.create(command)).isEqualTo(new ManualPaymentResult.Busy(Duration.ofSeconds(17)));
        verify(coreBank, never()).debit(any());
        assertThat(idempotency.releases).isZero();
    }

    @Test
    void sameKeyDifferentBodyIsRejectedWithoutProcessing() {
        idempotency.next = new IdempotencyPort.Claim.RequestMismatch();

        assertThat(service.create(command)).isInstanceOf(ManualPaymentResult.KeyReused.class);
        verify(coreBank, never()).debit(any());
    }

    @Test
    @DisplayName("Lần trước đã tạo payment rồi lỗi (5xx): lần gửi lại trả payment đó, không trừ tiền lần nữa")
    void retryAfterServerErrorFindsEarlierPaymentInsteadOfDebitingAgain() {
        Payment earlier = Payment.initiate(ids.newId(), failedAutoDebit().charge(), PaymentChannel.MANUAL_API,
                        command.paymentIdempotencyKey(), NOW)
                .markProcessing(NOW)
                .markSucceeded("MCB-EARLIER", NOW)
                .withVersion(2);
        when(payments.findByIdempotencyKey(command.paymentIdempotencyKey())).thenReturn(Optional.of(earlier));

        ManualPaymentResult result = service.create(command);

        assertThat(result).isInstanceOfSatisfying(ManualPaymentResult.Completed.class, c -> {
            assertThat(c.payment().id()).isEqualTo(earlier.id());
            assertThat(c.replayed()).isTrue();
        });
        verify(coreBank, never()).debit(any());
        verify(payments, never()).insert(any());
        assertThat(idempotency.completed).hasSize(1);
    }

    // ------------------------------------------------------------------ có được thu không (Q1, ADR-0013)

    @Test
    void installmentNeverCollectedIsNotCollectable() {
        when(payments.findLatestByPremiumScheduleId(SCHEDULE_ID)).thenReturn(Optional.empty());

        assertRejectedAndStored(Rejection.INSTALLMENT_NOT_COLLECTABLE);
    }

    @Test
    void paidInstallmentIsRejected() {
        when(payments.findLatestByPremiumScheduleId(SCHEDULE_ID))
                .thenReturn(Optional.of(autoDebit().markSucceeded("MCB-1", NOW).withVersion(2)));

        assertRejectedAndStored(Rejection.INSTALLMENT_ALREADY_PAID);
    }

    @Test
    @DisplayName("Q1 mặc định: kỳ đang có lần thu UNKNOWN thì API không được thu chồng")
    void installmentWithPaymentInFlightIsRejectedPerQ1() {
        when(payments.findLatestByPremiumScheduleId(SCHEDULE_ID))
                .thenReturn(Optional.of(autoDebit().markUnknown("timeout", NOW).withVersion(2)));

        assertRejectedAndStored(Rejection.PAYMENT_IN_PROGRESS);
    }

    @Test
    @DisplayName("Số tiền client gửi khác phí của kỳ: từ chối, không thu theo số tiền client")
    void amountDifferentFromInstallmentIsRejected() {
        when(payments.findLatestByPremiumScheduleId(SCHEDULE_ID)).thenReturn(Optional.of(failedAutoDebit()));
        command = new CreateManualPaymentCommand(
                "teller-app", "idem-key-0001", "a".repeat(64), SCHEDULE_ID, Money.of("1000000", "VND"));

        assertRejectedAndStored(Rejection.AMOUNT_MISMATCH);
    }

    @Test
    @DisplayName("Auto-debit chen vào giữa lúc kiểm tra và TX1: partial unique index chặn, trả 409, không gọi ngân hàng")
    void autoDebitRacingInIsCaughtByPartialUniqueIndex() {
        when(payments.findLatestByPremiumScheduleId(SCHEDULE_ID)).thenReturn(Optional.of(failedAutoDebit()));
        doThrow(new ActivePaymentAlreadyExistsException(SCHEDULE_ID, new RuntimeException("dup")))
                .when(payments)
                .insert(any());
        when(payments.findActiveByPremiumScheduleId(SCHEDULE_ID))
                .thenReturn(Optional.of(autoDebit().withVersion(1)));

        assertRejectedAndStored(Rejection.PAYMENT_IN_PROGRESS);
    }

    // ------------------------------------------------------------------ lỗi tạm thời

    @Test
    @DisplayName("Hợp đồng đang có lệnh tiền khác: nhả khóa idempotency, 409, không lưu gì")
    void busyPolicyLockReleasesKeyAndStoresNothing() {
        when(payments.findLatestByPremiumScheduleId(SCHEDULE_ID)).thenReturn(Optional.of(failedAutoDebit()));
        locks.busy = true;

        assertThat(service.create(command)).isInstanceOf(ManualPaymentResult.Busy.class);
        assertThat(idempotency.releases).isEqualTo(1);
        assertThat(idempotency.completed).isEmpty();
        verify(payments, never()).insert(any());
    }

    @Test
    @DisplayName("Lỗi không lường trước: nhả khóa để client gửi lại, lỗi vẫn nổi lên (5xx)")
    void unexpectedErrorReleasesKeyAndPropagates() {
        when(payments.findLatestByPremiumScheduleId(SCHEDULE_ID)).thenThrow(new IllegalStateException("DB down"));

        assertThatThrownBy(() -> service.create(command)).hasMessage("DB down");
        assertThat(idempotency.releases).isEqualTo(1);
        assertThat(idempotency.completed).isEmpty();
    }

    // ------------------------------------------------------------------ hỗ trợ

    private void assertRejectedAndStored(Rejection expected) {
        ManualPaymentResult result = service.create(command);

        assertThat(result).isInstanceOfSatisfying(
                ManualPaymentResult.Rejected.class, r -> assertThat(r.rejection()).isEqualTo(expected));
        assertThat(idempotency.completed).singleElement().satisfies(s -> {
            assertThat(s.rejection()).isEqualTo(expected);
            assertThat(s.status()).isEqualTo(expected.responseStatus());
        });
        verify(coreBank, never()).debit(any());
    }

    /** Lần auto-debit trước của kỳ, đang PROCESSING. */
    private Payment autoDebit() {
        InstallmentCharge charge = new InstallmentCharge(
                UUID.fromString("0193f000-0000-7000-8000-000000000101"),
                SCHEDULE_ID,
                3,
                "CUS-00187",
                "ACCTKN-00187-01",
                PREMIUM);
        return Payment.initiate(ids.newId(), charge, PaymentChannel.AUTO_DEBIT, "autodebit:" + SCHEDULE_ID + ":1",
                        NOW.minusSeconds(3600))
                .markProcessing(NOW.minusSeconds(3600));
    }

    private Payment failedAutoDebit() {
        return autoDebit().markFailed("INSUFFICIENT_FUNDS", "Số dư không đủ", NOW.minusSeconds(3590)).withVersion(2);
    }

    private final class FakeIdempotency implements IdempotencyPort {
        Claim next = new Claim.Acquired(false);
        final List<StoredResponse> completed = new ArrayList<>();
        final List<Integer> completedInTx = new ArrayList<>();
        int releases;

        @Override
        public Claim claim(IdempotencyKey key, String requestHash, Instant now) {
            return next;
        }

        @Override
        public boolean complete(IdempotencyKey key, StoredResponse response, Instant now) {
            completed.add(response);
            completedInTx.add(tx.current);
            return true;
        }

        @Override
        public void release(IdempotencyKey key) {
            releases++;
        }
    }

    private static final class FakeLock implements DistributedLockPort {
        final List<String> keys = new ArrayList<>();
        boolean busy;

        @Override
        public <T> T callWithLock(String key, Duration waitTime, Supplier<T> action) {
            keys.add(key);
            if (busy) {
                throw new LockNotAcquiredException(key, waitTime);
            }
            return action.get();
        }
    }

    /** Đánh số transaction; ghi lại transaction nào chứa update PROCESSING → kết quả. */
    private static final class RecordingTx implements TransactionOperations {
        int count;
        int current;
        int txOfLastUpdateFromProcessing;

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
