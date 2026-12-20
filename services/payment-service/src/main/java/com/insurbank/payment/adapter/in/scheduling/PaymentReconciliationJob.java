package com.insurbank.payment.adapter.in.scheduling;

import com.insurbank.payment.application.port.in.ReconcileDisbursementsUseCase;
import com.insurbank.payment.application.port.in.ReconcilePaymentsUseCase;
import com.insurbank.payment.application.port.in.ReconciliationSummary;
import com.insurbank.payment.application.port.in.ReconciliationSummary.Outcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Chạy đối soát theo chu kỳ trên mọi pod (ADR-0012). Không cần bầu leader: use case an toàn khi chạy song song
 * (optimistic lock đảm bảo mỗi payment, mỗi lệnh chi chỉ được chốt một lần).
 *
 * <p>Mỗi lượt đối soát payment trước, rồi lệnh chi bồi thường; lỗi của phần này không chặn phần kia. Chỉ gọi use
 * case và ghi metric {@code payment.reconciliation.payments{outcome}} và
 * {@code payment.reconciliation.disbursements{outcome}}, không chứa logic nghiệp vụ.
 */
@Component
@ConditionalOnProperty(prefix = "insurbank.reconciliation", name = "enabled", havingValue = "true", matchIfMissing = true)
class PaymentReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconciliationJob.class);

    private final ReconcilePaymentsUseCase payments;
    private final ReconcileDisbursementsUseCase disbursements;
    private final Map<Outcome, Counter> paymentCounters;
    private final Map<Outcome, Counter> disbursementCounters;

    PaymentReconciliationJob(
            ReconcilePaymentsUseCase payments, ReconcileDisbursementsUseCase disbursements, MeterRegistry meters) {
        this.payments = payments;
        this.disbursements = disbursements;
        this.paymentCounters = counters(meters, "payment.reconciliation.payments");
        this.disbursementCounters = counters(meters, "payment.reconciliation.disbursements");
    }

    @Scheduled(
            fixedDelayString = "${insurbank.reconciliation.interval-ms:60000}",
            initialDelayString = "${insurbank.reconciliation.initial-delay-ms:30000}")
    void run() {
        runSafely("payment", payments::reconcileStuckPayments, paymentCounters);
        runSafely("lệnh chi", disbursements::reconcileStuckDisbursements, disbursementCounters);
    }

    private static void runSafely(String kind, Supplier<ReconciliationSummary> pass, Map<Outcome, Counter> counters) {
        try {
            ReconciliationSummary summary = pass.get();
            for (Outcome outcome : Outcome.values()) {
                counters.get(outcome).increment(summary.count(outcome));
            }
        } catch (RuntimeException e) {
            // Lỗi cả lượt (VD DB không truy cập được): lượt sau chạy lại, không để exception giết luồng scheduler
            log.warn("Lượt đối soát {} lỗi, chạy lại ở lượt sau: {}", kind, e.toString());
        }
    }

    private static Map<Outcome, Counter> counters(MeterRegistry meters, String name) {
        Map<Outcome, Counter> counters = new EnumMap<>(Outcome.class);
        for (Outcome outcome : Outcome.values()) {
            counters.put(outcome, meters.counter(name, "outcome", outcome.name()));
        }
        return counters;
    }
}
