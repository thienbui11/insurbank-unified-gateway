package com.insurbank.payment.adapter.in.scheduling;

import com.insurbank.payment.application.port.in.ReconcilePaymentsUseCase;
import com.insurbank.payment.application.port.in.ReconciliationSummary;
import com.insurbank.payment.application.port.in.ReconciliationSummary.Outcome;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Chạy đối soát theo chu kỳ trên mọi pod (ADR-0012). Không cần bầu leader: use case an toàn khi chạy song song
 * (Redis lock theo hợp đồng giảm việc trùng, optimistic lock đảm bảo mỗi payment chỉ được chốt một lần).
 *
 * <p>Chỉ gọi use case và ghi metric {@code payment.reconciliation.payments{outcome}}, không chứa logic nghiệp vụ.
 */
@Component
@ConditionalOnProperty(prefix = "insurbank.reconciliation", name = "enabled", havingValue = "true", matchIfMissing = true)
class PaymentReconciliationJob {

    private static final Logger log = LoggerFactory.getLogger(PaymentReconciliationJob.class);

    private final ReconcilePaymentsUseCase useCase;
    private final Map<Outcome, Counter> counters = new EnumMap<>(Outcome.class);

    PaymentReconciliationJob(ReconcilePaymentsUseCase useCase, MeterRegistry meters) {
        this.useCase = useCase;
        for (Outcome outcome : Outcome.values()) {
            counters.put(outcome, meters.counter("payment.reconciliation.payments", "outcome", outcome.name()));
        }
    }

    @Scheduled(
            fixedDelayString = "${insurbank.reconciliation.interval-ms:60000}",
            initialDelayString = "${insurbank.reconciliation.initial-delay-ms:30000}")
    void run() {
        try {
            ReconciliationSummary summary = useCase.reconcileStuckPayments();
            for (Outcome outcome : Outcome.values()) {
                counters.get(outcome).increment(summary.count(outcome));
            }
        } catch (RuntimeException e) {
            // Lỗi cả lượt (VD DB không truy cập được): lượt sau chạy lại, không để exception giết luồng scheduler
            log.warn("Lượt đối soát lỗi, chạy lại ở lượt sau: {}", e.toString());
        }
    }
}
