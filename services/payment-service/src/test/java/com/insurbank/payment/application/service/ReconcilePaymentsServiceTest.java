package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.insurbank.payment.application.port.in.ReconciliationSummary;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.DebitInquiry;
import com.insurbank.payment.application.port.out.DistributedLockPort;
import com.insurbank.payment.application.port.out.IdGenerator;
import com.insurbank.payment.application.port.out.LockNotAcquiredException;
import com.insurbank.payment.application.port.out.OutboxPort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort.UnresolvedCursor;
import com.insurbank.payment.domain.event.PaymentEvent;
import com.insurbank.payment.domain.event.PaymentFailed;
import com.insurbank.payment.domain.event.PaymentSucceeded;
import com.insurbank.payment.domain.model.InstallmentCharge;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.Payment;
import com.insurbank.payment.domain.model.PaymentChannel;
import com.insurbank.payment.domain.model.PaymentStatus;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionOperations;

/** Unit test đối soát (ADR-0012) với port giả, không Spring, không DB. */
class ReconcilePaymentsServiceTest {

    /** Thời điểm tạo payment; lệnh trích nợ hết hạn lúc T0 + 2 phút. */
    private static final Instant T0 = Instant.parse("2026-11-15T01:00:00Z");

    private static final Duration MIN_AGE = Duration.ofMinutes(2);
    private static final Duration GRACE = Duration.ofMinutes(5);
    private static final Instant CERTAIN_AFTER = T0.plus(Payment.DEBIT_INSTRUCTION_VALIDITY).plus(GRACE);

    private final PaymentPersistencePort payments = mock(PaymentPersistencePort.class);
    private final OutboxPort outbox = mock(OutboxPort.class);
    private final CoreBankPort coreBank = mock(CoreBankPort.class);
    private final BusyAwareLock locks = new BusyAwareLock();
    private final AtomicLong idSeq = new AtomicLong(0x900);
    private final IdGenerator ids = () -> new UUID(0x0193f00000007000L, 0x8000000000000000L | idSeq.getAndIncrement());

    @BeforeEach
    void setUp() {
        // Giả lập DB: mỗi update tăng version; test nào cần lỗi optimistic lock thì stub đè
        when(payments.update(any(), any())).thenAnswer(inv -> {
            Payment p = inv.getArgument(0);
            return p.withVersion(p.version() + 1);
        });
    }

    @AfterEach
    void neverResendsDebit() {
        // Bất biến quan trọng nhất: đối soát chỉ hỏi, không bao giờ gửi lại lệnh trừ tiền
        verify(coreBank, never()).debit(any());
    }

    // ------------------------------------------------------------------ câu trả lời của ngân hàng

    @Test
    @DisplayName("Ngân hàng đã trừ tiền: UNKNOWN → SUCCEEDED, ghi PaymentSucceeded vào outbox")
    void approvedInquiryMarksSucceededAndWritesEvent() {
        Payment unknown = unknown(1);
        givenCandidates(unknown);
        when(coreBank.inquire(unknown.id())).thenReturn(new DebitInquiry.Approved("MCB-0042"));

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckPayments();

        assertThat(summary.succeeded()).isEqualTo(1);
        ArgumentCaptor<Payment> saved = ArgumentCaptor.forClass(Payment.class);
        verify(payments).update(saved.capture(), eq(PaymentStatus.UNKNOWN));
        assertThat(saved.getValue().status()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(saved.getValue().bankReference()).isEqualTo("MCB-0042");
        assertThat(saved.getValue().version()).as("cập nhật theo version vừa đọc (optimistic lock)").isEqualTo(3L);
        assertThat(captureOutbox()).isInstanceOf(PaymentSucceeded.class);
    }

    @Test
    @DisplayName("Ngân hàng đã từ chối: PROCESSING → FAILED, giữ nguyên mã lỗi và cờ retryable của ngân hàng")
    void declinedInquiryMarksFailedWithBankRetryableFlag() {
        Payment processing = processing(1);
        givenCandidates(processing);
        when(coreBank.inquire(processing.id()))
                .thenReturn(new DebitInquiry.Declined("ACCOUNT_BLOCKED", "Tài khoản bị khóa", false));

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckPayments();

        assertThat(summary.failed()).isEqualTo(1);
        verify(payments).update(any(), eq(PaymentStatus.PROCESSING));
        assertThat(captureOutbox()).isInstanceOfSatisfying(PaymentFailed.class, f -> {
            assertThat(f.failureCode()).isEqualTo("ACCOUNT_BLOCKED");
            assertThat(f.retryable()).isFalse();
        });
    }

    @Test
    void inProgressAtBankLeavesPaymentUntouched() {
        Payment unknown = unknown(1);
        givenCandidates(unknown);
        when(coreBank.inquire(unknown.id())).thenReturn(new DebitInquiry.InProgress());

        ReconciliationSummary summary = service(CERTAIN_AFTER.plus(Duration.ofHours(1))).reconcileStuckPayments();

        assertThat(summary.unresolved()).isEqualTo(1);
        verify(payments, never()).update(any(), any());
        verify(outbox, never()).append(any());
    }

    @Test
    @DisplayName("Ngân hàng chưa có lệnh, lệnh chưa hết hạn + grace: chưa được kết luận, lệnh có thể đang trên đường")
    void notFoundBeforeInstructionCertainlyExpiredLeavesPaymentUntouched() {
        Payment processing = processing(1);
        givenCandidates(processing);
        when(coreBank.inquire(processing.id())).thenReturn(new DebitInquiry.NotFound());

        ReconciliationSummary summary = service(CERTAIN_AFTER.minusSeconds(1)).reconcileStuckPayments();

        assertThat(summary.unresolved()).isEqualTo(1);
        verify(payments, never()).update(any(), any());
        verify(outbox, never()).append(any());
    }

    @Test
    @DisplayName("Ngân hàng không có lệnh và lệnh đã hết hạn + grace: FAILED BANK_NOT_RECEIVED, thu lại được")
    void notFoundAfterInstructionExpiredFailsAsBankNotReceived() {
        Payment processing = processing(1);
        givenCandidates(processing);
        when(coreBank.inquire(processing.id())).thenReturn(new DebitInquiry.NotFound());

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckPayments();

        assertThat(summary.failed()).isEqualTo(1);
        ArgumentCaptor<Payment> saved = ArgumentCaptor.forClass(Payment.class);
        verify(payments).update(saved.capture(), eq(PaymentStatus.PROCESSING));
        assertThat(saved.getValue().failureCode()).isEqualTo(ReconcilePaymentsService.BANK_NOT_RECEIVED);
        assertThat(captureOutbox())
                .isInstanceOfSatisfying(PaymentFailed.class, f -> assertThat(f.retryable()).isTrue());
    }

    // ------------------------------------------------------------------ chạy song song, lỗi

    @Test
    @DisplayName("Payment đã được pod khác chốt khi đọc lại: không hỏi ngân hàng, không ghi gì")
    void paymentResolvedElsewhereIsSkippedWithoutAskingBank() {
        Payment unknown = unknown(1);
        givenCandidates(unknown);
        when(payments.findById(unknown.id()))
                .thenReturn(Optional.of(unknown.markSucceeded("MCB-OTHER-POD", CERTAIN_AFTER).withVersion(4)));

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckPayments();

        assertThat(summary.skipped()).isEqualTo(1);
        verify(coreBank, never()).inquire(any());
        verify(payments, never()).update(any(), any());
    }

    @Test
    @DisplayName("Pod khác chốt trước giữa lúc hỏi ngân hàng và lúc ghi: optimistic lock chặn, không có sự kiện thứ hai")
    void concurrentResolutionLosesOptimisticLockAndWritesNoEvent() {
        Payment unknown = unknown(1);
        givenCandidates(unknown);
        when(coreBank.inquire(unknown.id())).thenReturn(new DebitInquiry.Approved("MCB-0042"));
        doThrow(new OptimisticLockingFailureException("version đã đổi")).when(payments).update(any(), any());

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckPayments();

        assertThat(summary.skipped()).isEqualTo(1);
        verify(outbox, never()).append(any());
    }

    @Test
    void busyPolicyLockSkipsPaymentUntilNextRun() {
        Payment unknown = unknown(1);
        givenCandidates(unknown);
        locks.busy = true;

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckPayments();

        assertThat(summary.skipped()).isEqualTo(1);
        assertThat(locks.lastKey).isEqualTo("lock:policy:" + unknown.policyId());
        verify(coreBank, never()).inquire(any());
    }

    @Test
    @DisplayName("Redis sập: fail-closed, không hỏi ngân hàng, không chốt gì; lượt sau chạy lại")
    void redisDownFailsClosedAndLeavesPaymentUntouched() {
        Payment unknown = unknown(1);
        givenCandidates(unknown);
        locks.down = true;

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckPayments();

        assertThat(summary.errors()).isEqualTo(1);
        verify(coreBank, never()).inquire(any());
        verify(payments, never()).update(any(), any());
        verify(outbox, never()).append(any());
    }

    @Test
    @DisplayName("Không hỏi được ngân hàng cho một payment: payment đó giữ nguyên, các payment khác vẫn được đối soát")
    void inquiryErrorIsIsolatedToOnePayment() {
        Payment first = unknown(1);
        Payment second = unknown(2);
        givenCandidates(first, second);
        when(coreBank.inquire(first.id())).thenThrow(new IllegalStateException("core bank 503"));
        when(coreBank.inquire(second.id())).thenReturn(new DebitInquiry.Approved("MCB-0002"));

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckPayments();

        assertThat(summary.errors()).isEqualTo(1);
        assertThat(summary.succeeded()).isEqualTo(1);
        ArgumentCaptor<Payment> saved = ArgumentCaptor.forClass(Payment.class);
        verify(payments).update(saved.capture(), eq(PaymentStatus.UNKNOWN));
        assertThat(saved.getValue().id()).as("chỉ payment thứ hai được chốt").isEqualTo(second.id());
    }

    // ------------------------------------------------------------------ chọn ứng viên

    @Test
    @DisplayName("Chỉ xét payment đứng yên quá min-age; duyệt keyset theo (updatedAt, id) và dừng ở max-per-run")
    void pagesWithKeysetCursorUpToMaxPerRun() {
        Payment p1 = unknown(1);
        Payment p2 = unknown(2);
        Payment p3 = unknown(3);
        Instant now = CERTAIN_AFTER;
        when(payments.findAwaitingReconciliation(any(), eq(UnresolvedCursor.START), anyInt()))
                .thenReturn(List.of(p1, p2));
        when(payments.findAwaitingReconciliation(any(), eq(UnresolvedCursor.after(p2)), anyInt()))
                .thenReturn(List.of(p3));
        for (Payment p : List.of(p1, p2, p3)) {
            when(payments.findById(p.id())).thenReturn(Optional.of(p));
            when(coreBank.inquire(p.id())).thenReturn(new DebitInquiry.InProgress());
        }

        ReconciliationSummary summary =
                service(now, new ReconciliationSettings(MIN_AGE, GRACE, 2, 3)).reconcileStuckPayments();

        assertThat(summary.unresolved()).isEqualTo(3);
        verify(payments).findAwaitingReconciliation(now.minus(MIN_AGE), UnresolvedCursor.START, 2);
        verify(payments).findAwaitingReconciliation(now.minus(MIN_AGE), UnresolvedCursor.after(p2), 1);
    }

    @Test
    void noStuckPaymentsMeansNoBankCalls() {
        when(payments.findAwaitingReconciliation(any(), any(), anyInt())).thenReturn(List.of());

        assertThat(service(CERTAIN_AFTER).reconcileStuckPayments()).isEqualTo(ReconciliationSummary.EMPTY);
        verify(coreBank, never()).inquire(any());
    }

    // ------------------------------------------------------------------ hỗ trợ

    private ReconcilePaymentsService service(Instant now) {
        return service(now, new ReconciliationSettings(MIN_AGE, GRACE, 100, 1000));
    }

    private ReconcilePaymentsService service(Instant now, ReconciliationSettings settings) {
        return new ReconcilePaymentsService(
                payments,
                outbox,
                coreBank,
                locks,
                ids,
                Clock.fixed(now, ZoneOffset.UTC),
                TransactionOperations.withoutTransaction(),
                TransactionOperations.withoutTransaction(),
                settings);
    }

    private void givenCandidates(Payment... candidates) {
        when(payments.findAwaitingReconciliation(any(), eq(UnresolvedCursor.START), anyInt()))
                .thenReturn(List.of(candidates));
        for (Payment p : candidates) {
            when(payments.findById(p.id())).thenReturn(Optional.of(p));
        }
    }

    private PaymentEvent captureOutbox() {
        ArgumentCaptor<PaymentEvent> event = ArgumentCaptor.forClass(PaymentEvent.class);
        verify(outbox).append(event.capture());
        return event.getValue();
    }

    /** Payment đã lưu, đứng ở PROCESSING từ T0 (pod chết sau TX1). */
    private static Payment processing(int n) {
        return Payment.initiate(paymentId(n), charge(n), PaymentChannel.AUTO_DEBIT, "autodebit:" + n + ":1", T0)
                .markProcessing(T0)
                .withVersion(1);
    }

    /** Payment đã lưu, UNKNOWN sau khi ngân hàng timeout. */
    private static Payment unknown(int n) {
        return Payment.initiate(paymentId(n), charge(n), PaymentChannel.AUTO_DEBIT, "autodebit:" + n + ":1", T0)
                .markProcessing(T0)
                .markUnknown("read timed out", T0.plusSeconds(5 + n))
                .withVersion(3);
    }

    private static UUID paymentId(int n) {
        return new UUID(0x0193f00000007000L, 0x8000000000000300L + n);
    }

    private static InstallmentCharge charge(int n) {
        return new InstallmentCharge(
                new UUID(0x0193f00000007000L, 0x8000000000000100L + n),
                new UUID(0x0193f00000007000L, 0x8000000000000200L + n),
                1,
                "CUS-00187",
                "ACCTKN-00187-01",
                Money.of("1250000", "VND"));
    }

    private static final class BusyAwareLock implements DistributedLockPort {
        boolean busy;
        boolean down;
        String lastKey;

        @Override
        public <T> T callWithLock(String key, Duration waitTime, Supplier<T> action) {
            lastKey = key;
            if (down) {
                throw new IllegalStateException("Redis connection refused");
            }
            if (busy) {
                throw new LockNotAcquiredException(key, waitTime);
            }
            return action.get();
        }
    }
}
