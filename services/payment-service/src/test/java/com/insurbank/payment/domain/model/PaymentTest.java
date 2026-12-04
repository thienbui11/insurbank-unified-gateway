package com.insurbank.payment.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.insurbank.payment.domain.event.PaymentFailed;
import com.insurbank.payment.domain.event.PaymentSucceeded;
import com.insurbank.payment.domain.exception.InvalidPaymentTransitionException;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class PaymentTest {

    private static final Instant T0 = Instant.parse("2026-11-15T01:00:00Z");
    private static final Instant T1 = T0.plusSeconds(2);

    static InstallmentCharge charge() {
        return new InstallmentCharge(
                UUID.fromString("0193f000-0000-7000-8000-000000000101"),
                UUID.fromString("0193f000-0000-7000-8000-000000000201"),
                3,
                "CUS-00187",
                "ACCTKN-00187-01",
                Money.of("1250000", "VND"));
    }

    static Payment pending() {
        return Payment.initiate(
                UUID.fromString("0193f000-0000-7000-8000-000000000301"),
                charge(),
                PaymentChannel.AUTO_DEBIT,
                "autodebit:0193f000-0000-7000-8000-000000000201:1",
                T0);
    }

    @Test
    @DisplayName("Payment mới luôn bắt đầu ở PENDING, chưa có kết quả ngân hàng")
    void shouldStartAsPending() {
        Payment payment = pending();

        assertThat(payment.status()).isEqualTo(PaymentStatus.PENDING);
        assertThat(payment.bankReference()).isNull();
        assertThat(payment.completedAt()).isNull();
        assertThat(payment.version()).isNull();
    }

    @Test
    @DisplayName("Hạn lệnh trích nợ tính từ createdAt, không đổi theo các lần chuyển trạng thái")
    void debitInstructionExpiryIsAnchoredToCreation() {
        Payment unknown = pending().markProcessing(T1).markUnknown("timeout", T1.plusSeconds(30));

        assertThat(unknown.debitInstructionExpiresAt()).isEqualTo(T0.plus(Payment.DEBIT_INSTRUCTION_VALIDITY));
    }

    @ParameterizedTest
    @EnumSource(PaymentStatus.class)
    void onlyProcessingAndUnknownAwaitReconciliation(PaymentStatus status) {
        assertThat(status.awaitsReconciliation())
                .isEqualTo(status == PaymentStatus.PROCESSING || status == PaymentStatus.UNKNOWN);
    }

    @Test
    void shouldSucceedOnlyAfterProcessingAndRecordBankReference() {
        Payment succeeded = pending().markProcessing(T0).markSucceeded("MCB-0001", T1);

        assertThat(succeeded.status()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(succeeded.bankReference()).isEqualTo("MCB-0001");
        assertThat(succeeded.completedAt()).isEqualTo(T1);
        assertThat(succeeded.updatedAt()).isEqualTo(T1);
    }

    @Test
    void shouldNotSucceedWithoutBankReference() {
        Payment processing = pending().markProcessing(T0);

        assertThatThrownBy(() -> processing.markSucceeded(" ", T1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldNotCallBankStateDirectlyFromPending() {
        assertThatThrownBy(() -> pending().markSucceeded("MCB-0001", T1))
                .isInstanceOf(InvalidPaymentTransitionException.class)
                .hasMessageContaining("PENDING")
                .hasMessageContaining("SUCCEEDED");
    }

    @Test
    void shouldRecordFailureAsTerminal() {
        Payment failed = pending().markProcessing(T0).markFailed("INSUFFICIENT_FUNDS", "Số dư không đủ", T1);

        assertThat(failed.status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(failed.status().isActive()).isFalse();
        assertThat(failed.failureCode()).isEqualTo("INSUFFICIENT_FUNDS");
        assertThat(failed.completedAt()).isEqualTo(T1);
    }

    @Test
    @DisplayName("UNKNOWN chưa phải trạng thái cuối và vẫn chặn payment mới cho kỳ phí")
    void unknownIsNotTerminalAndStillActive() {
        Payment unknown = pending().markProcessing(T0).markUnknown("Timeout khi gọi ngân hàng", T1);

        assertThat(unknown.status()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(unknown.status().isActive()).isTrue();
        assertThat(unknown.completedAt()).isNull();
        // Đối soát có thể chốt UNKNOWN thành SUCCEEDED
        assertThat(unknown.markSucceeded("MCB-0002", T1.plusSeconds(60)).status())
                .isEqualTo(PaymentStatus.SUCCEEDED);
    }

    @ParameterizedTest
    @EnumSource(
            value = PaymentStatus.class,
            names = {"SUCCEEDED", "FAILED"})
    void terminalStatesAcceptNoTransition(PaymentStatus terminal) {
        for (PaymentStatus target : PaymentStatus.values()) {
            assertThat(terminal.canTransitionTo(target)).as("%s -> %s", terminal, target).isFalse();
        }
    }

    @Test
    void shouldNotFailAfterSuccess() {
        Payment succeeded = pending().markProcessing(T0).markSucceeded("MCB-0001", T1);

        assertThatThrownBy(() -> succeeded.markFailed("X", "late", T1))
                .isInstanceOf(InvalidPaymentTransitionException.class);
    }

    @Test
    void shouldBuildEventsMatchingAvroContract() {
        Payment succeeded = pending().markProcessing(T0).markSucceeded("MCB-0001", T1);
        UUID eventId = UUID.randomUUID();

        PaymentSucceeded event = succeeded.succeededEvent(eventId, T1);

        assertThat(event.eventId()).isEqualTo(eventId);
        assertThat(event.policyId()).isEqualTo(charge().policyId());
        assertThat(event.charge().amount()).isEqualTo(Money.of("1250000", "VND"));
        assertThat(event.bankReference()).isEqualTo("MCB-0001");
        assertThatThrownBy(() -> succeeded.failedEvent(eventId, T1, true)).isInstanceOf(IllegalStateException.class);

        Payment failed = pending().markProcessing(T0).markFailed("ACCOUNT_BLOCKED", null, T1);
        PaymentFailed failedEvent = failed.failedEvent(eventId, T1, false);
        assertThat(failedEvent.failureCode()).isEqualTo("ACCOUNT_BLOCKED");
        assertThat(failedEvent.retryable()).isFalse();
    }

    @Test
    void shouldNotLeakAccountTokenInToString() {
        assertThat(pending().toString()).doesNotContain("ACCTKN");
        assertThat(charge().toString()).doesNotContain("ACCTKN");
    }

    @Test
    void shouldRejectNonPositiveAmount() {
        assertThatThrownBy(() -> new InstallmentCharge(
                        UUID.randomUUID(), UUID.randomUUID(), 1, "CUS", "ACC", Money.of("0", "VND")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
