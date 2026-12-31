package com.insurbank.payment.infrastructure.observability;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.payment.application.command.ExecuteDisbursementCommand;
import com.insurbank.payment.application.command.RetryDisbursementCommand;
import com.insurbank.payment.application.port.in.ExecuteDisbursementUseCase;
import com.insurbank.payment.application.port.in.RetryDisbursementResult.Processed;
import com.insurbank.payment.application.port.in.RetryDisbursementUseCase;
import com.insurbank.payment.domain.model.DisbursementStatus;
import com.insurbank.payment.domain.model.Money;
import com.insurbank.payment.support.AbstractPaymentIT;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/** Gauge đứng sau cảnh báo {@code ClaimPayoutFailed}. Đo chênh lệch: database dùng chung với các IT khác. */
class FailedPayoutMetricsIT extends AbstractPaymentIT {

    @Autowired
    private MeterRegistry meters;

    @Autowired
    private ExecuteDisbursementUseCase disburse;

    @Autowired
    private RetryDisbursementUseCase retry;

    @Test
    @DisplayName("Đếm khoản chi thất bại chưa ai xử lý: chi lại vẫn thất bại thì còn một, chi lại thành công thì hết")
    void shouldCountOnlyFailedPayoutsNobodyHandled() {
        double before = unresolved();
        String account = openAccount("0", "FROZEN");

        UUID first = disburse.execute(ExecuteDisbursementCommand.ofApprovedClaim(
                        UUID.randomUUID(),
                        "CLM-IT-FM-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(),
                        UUID.randomUUID(),
                        account,
                        Money.of("8000000", "VND"),
                        "APPROVE",
                        8))
                .disbursementId();
        assertThat(unresolved()).isEqualTo(before + 1);

        Processed second = retry(first);
        assertThat(second.disbursement().status()).isEqualTo(DisbursementStatus.FAILED);
        assertThat(unresolved()).as("một hồ sơ, hai lần thất bại: vẫn là một việc phải làm").isEqualTo(before + 1);

        jdbc.update("UPDATE mock_core_bank.account SET status = 'ACTIVE' WHERE account_ref = ?", account);
        assertThat(retry(second.disbursement().id()).disbursement().status()).isEqualTo(DisbursementStatus.SUCCEEDED);
        assertThat(unresolved()).isEqualTo(before);
    }

    private Processed retry(UUID failedId) {
        return (Processed) retry.retry(new RetryDisbursementCommand(failedId, "reviewer-it"));
    }

    private double unresolved() {
        return meters.get("payment.disbursement.failed.unresolved").gauge().value();
    }
}
