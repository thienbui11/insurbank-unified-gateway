package com.insurbank.policy.adapter.in.scheduler;

import com.insurbank.policy.application.port.in.ScanDuePremiumsUseCase;
import com.insurbank.policy.application.port.in.ScanDuePremiumsUseCase.DueScanResult;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Chạy {@link ScanDuePremiumsUseCase} theo chu kỳ trên mọi pod. Không cần khóa phân tán (ShedLock...): truy vấn
 * {@code FOR UPDATE SKIP LOCKED} đã chia kỳ phí cho các pod, không kỳ nào bị phát hai lần.
 */
@Component
@ConditionalOnProperty(prefix = "insurbank.due-premium-job", name = "enabled", havingValue = "true", matchIfMissing = true)
class DuePremiumJob {

    private static final Logger log = LoggerFactory.getLogger(DuePremiumJob.class);

    private final ScanDuePremiumsUseCase useCase;
    private final Counter published;
    private final Counter skipped;

    DuePremiumJob(ScanDuePremiumsUseCase useCase, MeterRegistry meters) {
        this.useCase = useCase;
        this.published = meters.counter("policy.premium.due.published");
        this.skipped = meters.counter("policy.premium.due.skipped");
    }

    @Scheduled(
            fixedDelayString = "${insurbank.due-premium-job.interval-ms:60000}",
            initialDelayString = "${insurbank.due-premium-job.initial-delay-ms:10000}")
    void run() {
        try {
            DueScanResult result = useCase.publishDuePremiums();
            published.increment(result.published());
            skipped.increment(result.skipped());
            if (result.published() > 0 || result.skipped() > 0) {
                log.info("DuePremiumJob: phát {} PremiumDue, bỏ qua {} kỳ lỗi dữ liệu", result.published(), result.skipped());
            }
        } catch (RuntimeException e) {
            // DB lỗi: lô đã rollback, lượt sau quét lại. Không ném ra để scheduler không ghi stack trace mỗi phút
            log.warn("DuePremiumJob lỗi, thử lại ở lượt sau: {}", e.toString());
        }
    }
}
