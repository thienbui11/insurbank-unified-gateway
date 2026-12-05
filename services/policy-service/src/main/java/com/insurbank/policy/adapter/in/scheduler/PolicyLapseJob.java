package com.insurbank.policy.adapter.in.scheduler;

import com.insurbank.policy.application.port.in.LapseOverduePoliciesUseCase;
import com.insurbank.policy.application.port.in.LapseOverduePoliciesUseCase.LapseRunResult;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Mỗi ngày đầu ngày (giờ Việt Nam) chuyển hợp đồng quá ân hạn sang {@code LAPSED}. Nhiều pod cùng chạy vẫn đúng: mỗi
 * hợp đồng được khóa dòng trước khi quyết định, pod sau thấy {@code LAPSED} thì bỏ qua.
 */
@Component
@ConditionalOnProperty(prefix = "insurbank.lapse-job", name = "enabled", havingValue = "true", matchIfMissing = true)
class PolicyLapseJob {

    private static final Logger log = LoggerFactory.getLogger(PolicyLapseJob.class);

    private final LapseOverduePoliciesUseCase useCase;
    private final MeterRegistry meters;

    PolicyLapseJob(LapseOverduePoliciesUseCase useCase, MeterRegistry meters) {
        this.useCase = useCase;
        this.meters = meters;
    }

    @Scheduled(
            cron = "${insurbank.lapse-job.cron:0 15 0 * * *}",
            zone = "${insurbank.premium-collection.business-zone:Asia/Ho_Chi_Minh}")
    void run() {
        try {
            LapseRunResult result = useCase.lapseExpiredGracePolicies();
            meters.counter("policy.lapsed").increment(result.lapsed());
            meters.counter("policy.lapse.errors").increment(result.errors());
        } catch (RuntimeException e) {
            log.warn("PolicyLapseJob lỗi, chạy lại vào ngày mai hoặc chạy tay: {}", e.toString());
        }
    }
}
