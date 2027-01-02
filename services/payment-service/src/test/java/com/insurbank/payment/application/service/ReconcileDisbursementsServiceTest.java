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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.insurbank.payment.application.port.in.ReconciliationSummary;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.application.port.out.CoreBankPort.CreditInquiry;
import com.insurbank.payment.application.port.out.DisbursementPersistencePort;
import com.insurbank.payment.application.port.out.PaymentPersistencePort.UnresolvedCursor;
import com.insurbank.payment.domain.model.ClaimPayout;
import com.insurbank.payment.domain.model.Disbursement;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionOperations;

/** Unit test đối soát lệnh chi bồi thường (ADR-0012, thiết kế tuần 9 mục 6) với port giả, không Spring, không DB. */
class ReconcileDisbursementsServiceTest {

    /** Thời điểm tạo lệnh chi; lệnh ghi có hết hạn lúc T0 + 2 phút. */
    private static final Instant T0 = Instant.parse("2026-12-20T01:00:00Z");

    private static final Duration MIN_AGE = Duration.ofMinutes(2);
    private static final Duration GRACE = Duration.ofMinutes(5);
    private static final Instant CERTAIN_AFTER = T0.plus(Disbursement.CREDIT_INSTRUCTION_VALIDITY).plus(GRACE);

    private final DisbursementPersistencePort disbursements = mock(DisbursementPersistencePort.class);
    private final CoreBankPort coreBank = mock(CoreBankPort.class);

    @BeforeEach
    void setUp() {
        // Giả lập DB: mỗi update tăng version; test nào cần lỗi optimistic lock thì stub đè
        when(disbursements.update(any(), any())).thenAnswer(inv -> {
            Disbursement d = inv.getArgument(0);
            return d.withVersion(d.version() + 1);
        });
    }

    @AfterEach
    void neverResendsCredit() {
        // Bất biến quan trọng nhất: đối soát chỉ hỏi, không bao giờ gửi lại lệnh chi tiền
        verify(coreBank, never()).credit(any());
    }

    // ------------------------------------------------------------------ câu trả lời của ngân hàng

    @Test
    @DisplayName("Ngân hàng đã ghi có: UNKNOWN → SUCCEEDED theo version vừa đọc")
    void creditedInquiryMarksSucceeded() {
        Disbursement unknown = unknown(1);
        givenCandidates(unknown);
        when(coreBank.inquireCredit(unknown.id())).thenReturn(new CreditInquiry.Credited("MCB-C-0042"));

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckDisbursements();

        assertThat(summary.succeeded()).isEqualTo(1);
        Disbursement saved = captureUpdate(DisbursementStatus.UNKNOWN);
        assertThat(saved.status()).isEqualTo(DisbursementStatus.SUCCEEDED);
        assertThat(saved.bankReference()).isEqualTo("MCB-C-0042");
        assertThat(saved.version()).as("cập nhật theo version vừa đọc (optimistic lock)").isEqualTo(2L);
    }

    @Test
    @DisplayName("Ngân hàng đã từ chối: PROCESSING → FAILED, giữ nguyên mã lỗi của ngân hàng")
    void declinedInquiryMarksFailedWithBankCode() {
        Disbursement processing = processing(1);
        givenCandidates(processing);
        when(coreBank.inquireCredit(processing.id()))
                .thenReturn(new CreditInquiry.Declined("ACCOUNT_BLOCKED", "Tài khoản bị khóa"));

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckDisbursements();

        assertThat(summary.failed()).isEqualTo(1);
        Disbursement saved = captureUpdate(DisbursementStatus.PROCESSING);
        assertThat(saved.status()).isEqualTo(DisbursementStatus.FAILED);
        assertThat(saved.failureCode()).isEqualTo("ACCOUNT_BLOCKED");
    }

    @Test
    @DisplayName("Mỗi lệnh chi được đối soát dưới mã hồ sơ của nó; xong lượt thì log không còn mang mã")
    void shouldReconcileUnderClaimId() {
        Disbursement unknown = unknown(1);
        givenCandidates(unknown);
        AtomicReference<String> duringBankCall = new AtomicReference<>();
        when(coreBank.inquireCredit(unknown.id())).thenAnswer(call -> {
            duringBankCall.set(MDC.get("correlation_id"));
            return new CreditInquiry.Credited("MCB-C-0042");
        });

        service(CERTAIN_AFTER).reconcileStuckDisbursements();

        assertThat(duringBankCall).hasValue(unknown.claimId());
        assertThat(MDC.get("correlation_id")).isNull();
    }

    @Test
    @DisplayName("Đối soát một lệnh chi bị lỗi: dòng log lỗi cũng mang mã hồ sơ")
    void shouldLogFailureUnderClaimId() {
        Disbursement unknown = unknown(1);
        givenCandidates(unknown);
        when(coreBank.inquireCredit(unknown.id())).thenThrow(new IllegalStateException("ngân hàng lỗi"));
        Logger logger = (Logger) LoggerFactory.getLogger(ReconcileDisbursementsService.class);
        ListAppender<ILoggingEvent> lines = new ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            service(CERTAIN_AFTER).reconcileStuckDisbursements();
        } finally {
            logger.detachAppender(lines);
        }

        assertThat(lines.list).filteredOn(line -> line.getLevel() == Level.WARN).singleElement().satisfies(
                line -> assertThat(line.getMDCPropertyMap()).containsEntry("correlation_id", unknown.claimId()));
    }

    @Test
    void inProgressAtBankLeavesDisbursementUntouched() {
        Disbursement unknown = unknown(1);
        givenCandidates(unknown);
        when(coreBank.inquireCredit(unknown.id())).thenReturn(new CreditInquiry.InProgress());

        ReconciliationSummary summary =
                service(CERTAIN_AFTER.plus(Duration.ofHours(1))).reconcileStuckDisbursements();

        assertThat(summary.unresolved()).isEqualTo(1);
        verify(disbursements, never()).update(any(), any());
    }

    @Test
    @DisplayName("Ngân hàng chưa có lệnh, lệnh chưa hết hạn + grace: chưa được kết luận, lệnh có thể đang trên đường")
    void notFoundBeforeInstructionCertainlyExpiredLeavesDisbursementUntouched() {
        Disbursement processing = processing(1);
        givenCandidates(processing);
        when(coreBank.inquireCredit(processing.id())).thenReturn(new CreditInquiry.NotFound());

        ReconciliationSummary summary = service(CERTAIN_AFTER.minusSeconds(1)).reconcileStuckDisbursements();

        assertThat(summary.unresolved()).isEqualTo(1);
        verify(disbursements, never()).update(any(), any());
    }

    @Test
    @DisplayName("Ngân hàng không có lệnh và lệnh đã hết hạn + grace: FAILED BANK_NOT_RECEIVED (chắc chắn chưa chi)")
    void notFoundAfterInstructionExpiredFailsAsBankNotReceived() {
        Disbursement processing = processing(1);
        givenCandidates(processing);
        when(coreBank.inquireCredit(processing.id())).thenReturn(new CreditInquiry.NotFound());

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckDisbursements();

        assertThat(summary.failed()).isEqualTo(1);
        Disbursement saved = captureUpdate(DisbursementStatus.PROCESSING);
        assertThat(saved.failureCode()).isEqualTo(ReconcileDisbursementsService.BANK_NOT_RECEIVED);
    }

    // ------------------------------------------------------------------ chạy song song, lỗi

    @Test
    @DisplayName("Lệnh chi đã được pod khác chốt khi đọc lại: không hỏi ngân hàng, không ghi gì")
    void disbursementResolvedElsewhereIsSkippedWithoutAskingBank() {
        Disbursement unknown = unknown(1);
        givenCandidates(unknown);
        when(disbursements.findById(unknown.id()))
                .thenReturn(Optional.of(unknown.markSucceeded("MCB-C-OTHER-POD", CERTAIN_AFTER).withVersion(3)));

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckDisbursements();

        assertThat(summary.skipped()).isEqualTo(1);
        verify(coreBank, never()).inquireCredit(any());
        verify(disbursements, never()).update(any(), any());
    }

    @Test
    @DisplayName("Pod khác chốt trước giữa lúc hỏi ngân hàng và lúc ghi: optimistic lock chặn, tính là bỏ qua")
    void concurrentResolutionLosesOptimisticLock() {
        Disbursement unknown = unknown(1);
        givenCandidates(unknown);
        when(coreBank.inquireCredit(unknown.id())).thenReturn(new CreditInquiry.Credited("MCB-C-0042"));
        doThrow(new OptimisticLockingFailureException("version đã đổi"))
                .when(disbursements)
                .update(any(), any());

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckDisbursements();

        assertThat(summary.skipped()).isEqualTo(1);
        assertThat(summary.succeeded()).isZero();
    }

    @Test
    @DisplayName("Không hỏi được ngân hàng cho một lệnh chi: lệnh đó giữ nguyên, các lệnh khác vẫn được đối soát")
    void inquiryErrorIsIsolatedToOneDisbursement() {
        Disbursement first = unknown(1);
        Disbursement second = unknown(2);
        givenCandidates(first, second);
        when(coreBank.inquireCredit(first.id())).thenThrow(new IllegalStateException("core bank 503"));
        when(coreBank.inquireCredit(second.id())).thenReturn(new CreditInquiry.Credited("MCB-C-0002"));

        ReconciliationSummary summary = service(CERTAIN_AFTER).reconcileStuckDisbursements();

        assertThat(summary.errors()).isEqualTo(1);
        assertThat(summary.succeeded()).isEqualTo(1);
        assertThat(captureUpdate(DisbursementStatus.UNKNOWN).id())
                .as("chỉ lệnh chi thứ hai được chốt")
                .isEqualTo(second.id());
    }

    // ------------------------------------------------------------------ chọn ứng viên

    @Test
    @DisplayName("Chỉ xét lệnh chi đứng yên quá min-age; duyệt keyset theo (updatedAt, id) và dừng ở max-per-run")
    void pagesWithKeysetCursorUpToMaxPerRun() {
        Disbursement d1 = unknown(1);
        Disbursement d2 = unknown(2);
        Disbursement d3 = unknown(3);
        Instant now = CERTAIN_AFTER;
        when(disbursements.findAwaitingReconciliation(any(), eq(UnresolvedCursor.START), anyInt()))
                .thenReturn(List.of(d1, d2));
        when(disbursements.findAwaitingReconciliation(any(), eq(UnresolvedCursor.after(d2)), anyInt()))
                .thenReturn(List.of(d3));
        for (Disbursement d : List.of(d1, d2, d3)) {
            when(disbursements.findById(d.id())).thenReturn(Optional.of(d));
            when(coreBank.inquireCredit(d.id())).thenReturn(new CreditInquiry.InProgress());
        }

        ReconciliationSummary summary =
                service(now, new ReconciliationSettings(MIN_AGE, GRACE, 2, 3)).reconcileStuckDisbursements();

        assertThat(summary.unresolved()).isEqualTo(3);
        verify(disbursements).findAwaitingReconciliation(now.minus(MIN_AGE), UnresolvedCursor.START, 2);
        verify(disbursements).findAwaitingReconciliation(now.minus(MIN_AGE), UnresolvedCursor.after(d2), 1);
    }

    @Test
    void noStuckDisbursementsMeansNoBankCalls() {
        when(disbursements.findAwaitingReconciliation(any(), any(), anyInt())).thenReturn(List.of());

        assertThat(service(CERTAIN_AFTER).reconcileStuckDisbursements()).isEqualTo(ReconciliationSummary.EMPTY);
        verify(coreBank, never()).inquireCredit(any());
    }

    // ------------------------------------------------------------------ hỗ trợ

    private ReconcileDisbursementsService service(Instant now) {
        return service(now, new ReconciliationSettings(MIN_AGE, GRACE, 100, 1000));
    }

    private ReconcileDisbursementsService service(Instant now, ReconciliationSettings settings) {
        return new ReconcileDisbursementsService(
                disbursements,
                coreBank,
                Clock.fixed(now, ZoneOffset.UTC),
                TransactionOperations.withoutTransaction(),
                TransactionOperations.withoutTransaction(),
                settings);
    }

    private void givenCandidates(Disbursement... candidates) {
        when(disbursements.findAwaitingReconciliation(any(), eq(UnresolvedCursor.START), anyInt()))
                .thenReturn(List.of(candidates));
        for (Disbursement d : candidates) {
            when(disbursements.findById(d.id())).thenReturn(Optional.of(d));
        }
    }

    private Disbursement captureUpdate(DisbursementStatus fromStatus) {
        ArgumentCaptor<Disbursement> saved = ArgumentCaptor.forClass(Disbursement.class);
        verify(disbursements).update(saved.capture(), eq(fromStatus));
        return saved.getValue();
    }

    /** Lệnh chi đã lưu, đứng ở PROCESSING từ T0 (pod chết sau TX1). */
    private static Disbursement processing(int n) {
        return Disbursement.initiate(disbursementId(n), payout(n), eventId(n), T0)
                .markProcessing(T0)
                .withVersion(1);
    }

    /** Lệnh chi đã lưu, UNKNOWN sau khi ngân hàng timeout. */
    private static Disbursement unknown(int n) {
        return Disbursement.initiate(disbursementId(n), payout(n), eventId(n), T0)
                .markProcessing(T0)
                .markUnknown("read timed out", T0.plusSeconds(5 + n))
                .withVersion(2);
    }

    private static UUID disbursementId(int n) {
        return new UUID(0x0193f00000007000L, 0x8000000000000500L + n);
    }

    private static UUID eventId(int n) {
        return new UUID(0x0193f00000007000L, 0x8000000000000600L + n);
    }

    private static ClaimPayout payout(int n) {
        return new ClaimPayout(
                "CLM-2026-" + n,
                new UUID(0x0193f00000007000L, 0x8000000000000100L + n),
                "ACCTKN-PAYOUT-0" + n,
                Money.of("8000000", "VND"));
    }
}
