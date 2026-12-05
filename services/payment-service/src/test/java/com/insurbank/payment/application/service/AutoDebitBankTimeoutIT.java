package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.insurbank.payment.application.command.ExecuteAutoDebitCommand;
import com.insurbank.payment.application.port.in.AutoDebitResult;
import com.insurbank.payment.application.port.in.ExecuteAutoDebitUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.domain.model.PaymentStatus;
import com.insurbank.payment.support.AbstractPaymentIT;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Ngân hàng timeout: tiền có thể đã bị trừ, nên payment phải đứng ở UNKNOWN và chặn mọi lần thu khác. */
class AutoDebitBankTimeoutIT extends AbstractPaymentIT {

    @MockitoBean
    private CoreBankPort coreBank;

    @Autowired
    private ExecuteAutoDebitUseCase useCase;

    @Test
    @DisplayName("Timeout → UNKNOWN, không retry, không phát sự kiện, lần thu mới cũng bị chặn cho tới khi đối soát")
    void timeoutLeavesPaymentUnknownAndBlocksFurtherCollection() {
        when(coreBank.debit(any())).thenThrow(new QueryTimeoutException("core bank read timed out"));
        UUID scheduleId = UUID.randomUUID();
        UUID firstEvent = UUID.randomUUID();

        AutoDebitResult first = useCase.execute(command(firstEvent, scheduleId, 1));

        assertThat(first.status()).isEqualTo(PaymentStatus.UNKNOWN);
        assertThat(jdbc.queryForObject(
                        "SELECT completed_at IS NULL FROM payment.payment WHERE id = ?", Boolean.class, first.paymentId()))
                .as("UNKNOWN chưa phải trạng thái cuối")
                .isTrue();
        assertThat(count("SELECT count(*) FROM payment.outbox_event WHERE payload ->> 'paymentId' = ?",
                        first.paymentId().toString()))
                .isZero();

        // Kafka giao lặp cùng lần thu → trả lại UNKNOWN
        AutoDebitResult replay = useCase.execute(command(firstEvent, scheduleId, 1));
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.status()).isEqualTo(PaymentStatus.UNKNOWN);

        // Sự kiện mới cho lần thu 2 cũng không được tạo payment: UNKNOWN nằm trong partial unique index
        AutoDebitResult nextAttempt = useCase.execute(command(UUID.randomUUID(), scheduleId, 2));
        assertThat(nextAttempt.replayed()).isTrue();
        assertThat(nextAttempt.paymentId()).isEqualTo(first.paymentId());

        verify(coreBank, times(1)).debit(any());
        assertThat(count("SELECT count(*) FROM payment.payment WHERE premium_schedule_id = ?", scheduleId))
                .isEqualTo(1);
    }

    private static ExecuteAutoDebitCommand command(UUID eventId, UUID scheduleId, int attempt) {
        return ExecuteAutoDebitCommand.of(
                eventId,
                UUID.randomUUID(),
                scheduleId,
                1,
                attempt,
                "CUS-IT",
                "ACCTKN-IT-TIMEOUT",
                Money.of("250000", "VND"));
    }
}
