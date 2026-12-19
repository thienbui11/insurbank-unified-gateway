package com.insurbank.payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.port.in.DisbursementResult;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
import com.insurbank.payment.application.port.out.CoreBankPort;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.support.AbstractPaymentIT;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Mất phản hồi khi ghi có: tiền có thể đã vào tài khoản khách, nên lệnh chi đứng ở UNKNOWN, không bao giờ gửi lại. */
class DisbursementBankTimeoutIT extends AbstractPaymentIT {

    @MockitoBean
    private CoreBankPort coreBank;

    @Autowired
    private ExecuteDisbursementUseCase useCase;

    @Test
    @DisplayName("Timeout → UNKNOWN, không retry; giao lại hay sự kiện mới cho cùng claim đều không tạo lệnh thứ hai")
    void timeoutLeavesDisbursementUnknownWithoutSecondInstruction() {
        when(coreBank.credit(any())).thenThrow(new QueryTimeoutException("core bank read timed out"));
        String claimId = "CLM-IT-TO-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
        UUID policyId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();

        DisbursementResult first = useCase.execute(command(eventId, claimId, policyId));

        assertThat(first.status()).isEqualTo(DisbursementStatus.UNKNOWN);
        assertThat(jdbc.queryForObject(
                        "SELECT completed_at IS NULL AND failure_message LIKE '%timed out%' FROM payment.disbursement"
                                + " WHERE id = ?",
                        Boolean.class,
                        first.disbursementId()))
                .as("UNKNOWN chưa phải trạng thái cuối, lưu lý do để đối soát")
                .isTrue();

        DisbursementResult redelivered = useCase.execute(command(eventId, claimId, policyId));
        DisbursementResult otherEvent = useCase.execute(command(UUID.randomUUID(), claimId, policyId));

        assertThat(redelivered.replayed()).isTrue();
        assertThat(otherEvent.replayed()).isTrue();
        assertThat(otherEvent.disbursementId()).isEqualTo(first.disbursementId());
        verify(coreBank, times(1)).credit(any());
        verify(coreBank, never()).debit(any());
        assertThat(count("SELECT count(*) FROM payment.disbursement WHERE claim_id = ?", claimId)).isEqualTo(1);
    }

    private static ExecuteDisbursementCommand command(UUID eventId, String claimId, UUID policyId) {
        return ExecuteDisbursementCommand.ofApprovedClaim(
                eventId, claimId, policyId, "ACCTKN-IT-TIMEOUT", Money.of("8000000", "VND"), "PARTIAL", 12);
    }
}
