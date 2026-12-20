package com.insurbank.payment.adapter.in.scheduling;

import static org.assertj.core.api.Assertions.assertThat;

import com.insurbank.payment.application.port.in.ReconciliationSummary;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Job chỉ điều phối: hai lượt đối soát độc lập, metric tách theo loại. */
class PaymentReconciliationJobTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @Test
    @DisplayName("Đối soát payment lỗi cả lượt: đối soát lệnh chi vẫn chạy và được đếm riêng")
    void disbursementPassRunsEvenWhenPaymentPassFails() {
        PaymentReconciliationJob job = new PaymentReconciliationJob(
                () -> {
                    throw new IllegalStateException("payment_db không truy cập được");
                },
                () -> new ReconciliationSummary(2, 1, 0, 0, 0),
                meters);

        job.run();

        assertThat(count("payment.reconciliation.disbursements", "SUCCEEDED")).isEqualTo(2);
        assertThat(count("payment.reconciliation.disbursements", "FAILED")).isEqualTo(1);
        assertThat(count("payment.reconciliation.payments", "SUCCEEDED")).isZero();
    }

    @Test
    void eachPassIncrementsItsOwnCounters() {
        PaymentReconciliationJob job = new PaymentReconciliationJob(
                () -> new ReconciliationSummary(0, 0, 3, 0, 0), () -> new ReconciliationSummary(0, 0, 0, 1, 1), meters);

        job.run();

        assertThat(count("payment.reconciliation.payments", "UNRESOLVED")).isEqualTo(3);
        assertThat(count("payment.reconciliation.disbursements", "UNRESOLVED")).isZero();
        assertThat(count("payment.reconciliation.disbursements", "SKIPPED")).isEqualTo(1);
        assertThat(count("payment.reconciliation.disbursements", "ERROR")).isEqualTo(1);
    }

    private double count(String name, String outcome) {
        return meters.get(name).tag("outcome", outcome).counter().count();
    }
}
